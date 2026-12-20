package org.espressh.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Text file service for Web Console editor tabs.
 * Relative paths resolve against the startup working directory; absolute paths are controlled by
 * the host OS user permissions. Enforces strict UTF-8, flat-object JSON decoding, trailing-symlink
 * rejection, SHA-256 optimistic concurrency, POSIX permission preservation, atomic replacement,
 * and reference-counted per-path lock cleanup.
 */
final class WebFileService {
  static final int MAX_FILE_BYTES = 1024 * 1024;
  static final int MAX_PUT_BODY_BYTES = 7 * 1024 * 1024;
  private static final byte[] UTF8_BOM = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  enum Eol {
    LF,
    CRLF,
    NONE,
    MIXED
  }

  record FileView(
      String path,
      String content,
      long mtimeMillis,
      String sha256,
      boolean readonly,
      boolean bom,
      Eol eol) {}

  record FileSaved(
      String path,
      long mtimeMillis,
      String sha256,
      boolean bom,
      Eol eol,
      boolean created) {}

  record PutRequest(String path, String content, String expectedSha256, boolean create) {}

  static final class FileApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final String createPath;

    FileApiException(int status, String code, String message) {
      this(status, code, message, null);
    }

    FileApiException(int status, String code, String message, String createPath) {
      super(message);
      this.status = status;
      this.code = code;
      this.createPath = createPath;
    }

    int status() { return status; }
    String code() { return code; }
    String createPath() { return createPath; }
  }

  private static final class LockEntry {
    final ReentrantLock lock = new ReentrantLock();
    int refs;
  }

  private final Path baseDir;
  private final HashMap<Path, LockEntry> pathLocks = new HashMap<>();

  WebFileService(Path baseDir) throws IOException {
    this.baseDir = baseDir.toRealPath();
  }

  Path baseDir() {
    return baseDir;
  }

  private LockEntry acquireLock(Path normalizedKey) {
    LockEntry entry;
    synchronized (pathLocks) {
      entry = pathLocks.computeIfAbsent(normalizedKey, k -> new LockEntry());
      entry.refs++;
    }
    entry.lock.lock();
    return entry;
  }

  private void releaseLock(Path normalizedKey, LockEntry entry) {
    entry.lock.unlock();
    synchronized (pathLocks) {
      if (--entry.refs == 0) {
        pathLocks.remove(normalizedKey, entry);
      }
    }
  }

  int activeLockCount() {
    synchronized (pathLocks) {
      return pathLocks.size();
    }
  }

  FileView readFile(String rawPath) {
    Path real = resolveTarget(validateRawPath(rawPath));
    LockEntry lock = acquireLock(real);
    try {
      requireRegularFile(real);
      RawFile raw = readBoundedUtf8(real);
      boolean readonly = !Files.isWritable(real) || raw.eol() == Eol.MIXED;
      long mtime = Files.getLastModifiedTime(real, LinkOption.NOFOLLOW_LINKS).toMillis();
      return new FileView(real.toString(), raw.content(), mtime, raw.sha256(), readonly, raw.bom(), raw.eol());
    } catch (NoSuchFileException missing) {
      // Give aliases of the same new file one tab identity before the first PUT.
      String createPath = Files.notExists(real, LinkOption.NOFOLLOW_LINKS)
              && Files.isWritable(real.getParent()) ? real.toString() : null;
      throw new FileApiException(404, "FILE_NOT_FOUND", "File not found", createPath);
    } catch (IOException io) {
      throw new FileApiException(403, "ACCESS_DENIED", "Unable to read file");
    } finally {
      releaseLock(real, lock);
    }
  }

  FileSaved writeFile(PutRequest req) {
    if (req.content().indexOf('\0') >= 0 || req.content().indexOf('\r') >= 0) {
      throw new FileApiException(400, "INVALID_FILE_REQUEST", "Content must not contain NUL or CR");
    }
    Path candidate = validateRawPath(req.path());
    Path target;
    try {
      target = resolveTarget(candidate);
    } catch (FileApiException ex) {
      if (!req.create() && ex.status() == 404) {
        throw new FileApiException(409, "FILE_CONFLICT", "Target file no longer exists");
      }
      throw ex;
    }
    LockEntry lock = acquireLock(target);
    try {
      if (req.create()) {
        return createNewFileLocked(target, req.content());
      }
      return updateExistingFileLocked(candidate, target, req.content(), req.expectedSha256());
    } finally {
      releaseLock(target, lock);
    }
  }

  private FileSaved createNewFileLocked(Path target, String content) {
    if (Files.isSymbolicLink(target)) {
      throw new FileApiException(403, "ACCESS_DENIED", "Symlink target not allowed");
    }
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > MAX_FILE_BYTES) {
      throw new FileApiException(413, "PAYLOAD_TOO_LARGE", "File exceeds 1 MiB limit");
    }
    boolean created = false;
    try {
      try (OutputStream out =
          Files.newOutputStream(
              target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        created = true;
        out.write(bytes);
      }
      long mtime = Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toMillis();
      return new FileSaved(target.toString(), mtime, sha256Hex(bytes), false, detectEol(content), true);
    } catch (FileAlreadyExistsException exists) {
      throw new FileApiException(409, "FILE_EXISTS", "File already exists");
    } catch (IOException io) {
      if (created) {
        try {
          Files.deleteIfExists(target);
        } catch (IOException ignored) {
          // Best-effort cleanup of newly created partial file.
        }
      }
      throw new FileApiException(403, "ACCESS_DENIED", "Unable to create file");
    }
  }

  private FileSaved updateExistingFileLocked(
      Path candidate, Path real, String content, String expectedSha256) {
    try {
      requireRegularFile(real);
    } catch (FileApiException ex) {
      if (ex.status() == 404) {
        throw new FileApiException(409, "FILE_CONFLICT", "Target file no longer exists");
      }
      throw ex;
    } catch (NoSuchFileException missing) {
      throw new FileApiException(409, "FILE_CONFLICT", "Target file no longer exists");
    } catch (IOException io) {
      throw new FileApiException(403, "ACCESS_DENIED", "Unable to access file");
    }

    if (!Files.isWritable(real)) {
      throw new FileApiException(403, "ACCESS_DENIED", "File is read-only");
    }

    RawFile current = readBoundedUtf8(real);
    if (!current.sha256().equals(expectedSha256)) {
      throw new FileApiException(409, "FILE_CONFLICT", "File changed on disk");
    }
    if (current.eol() == Eol.MIXED) {
      throw new FileApiException(409, "MIXED_EOL_READONLY", "Mixed line endings are read-only");
    }

    byte[] restored = encodeWithFormat(content, current.bom(), current.eol());
    if (restored.length > MAX_FILE_BYTES) {
      throw new FileApiException(413, "PAYLOAD_TOO_LARGE", "File exceeds 1 MiB limit");
    }

    Path parent = real.getParent();
    Path temp = null;
    try {
      Set<PosixFilePermission> perms = readPosixPermissions(real);
      temp = Files.createTempFile(parent, ".truffleshell-edit-", ".tmp");
      Files.write(temp, restored, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
      if (perms != null) {
        Files.setPosixFilePermissions(temp, perms);
      }

      // Re-verify path and version immediately prior to atomic replacement.
      Path verifyReal = resolveTarget(candidate);
      if (!verifyReal.equals(real)) {
        throw new FileApiException(409, "FILE_CONFLICT", "Target path changed");
      }
      requireRegularFile(verifyReal);
      RawFile verifyRaw = readBoundedUtf8(verifyReal);
      if (!verifyRaw.sha256().equals(expectedSha256)) {
        throw new FileApiException(409, "FILE_CONFLICT", "File changed on disk");
      }

      try {
        Files.move(
            temp,
            real,
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
        temp = null;
      } catch (AtomicMoveNotSupportedException unsupported) {
        throw new FileApiException(
            409, "ATOMIC_REPLACE_UNAVAILABLE", "Filesystem does not support atomic replace");
      }
      long mtime = Files.getLastModifiedTime(real, LinkOption.NOFOLLOW_LINKS).toMillis();
      Eol savedEol = content.indexOf('\n') < 0 ? Eol.NONE
          : current.eol() == Eol.CRLF ? Eol.CRLF : Eol.LF;
      return new FileSaved(
          real.toString(), mtime, sha256Hex(restored), current.bom(), savedEol, false);
    } catch (FileApiException api) {
      throw api;
    } catch (NoSuchFileException missing) {
      throw new FileApiException(409, "FILE_CONFLICT", "Target file no longer exists");
    } catch (IOException io) {
      throw new FileApiException(403, "ACCESS_DENIED", "Unable to write file");
    } finally {
      if (temp != null) {
        try {
          Files.deleteIfExists(temp);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      }
    }
  }

  private Set<PosixFilePermission> readPosixPermissions(Path path) throws IOException {
    if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      return null;
    }
    return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
        .permissions();
  }

  private Path validateRawPath(String rawPath) {
    if (rawPath == null || rawPath.isEmpty()) {
      throw new FileApiException(400, "INVALID_PATH", "Path is required");
    }
    if (rawPath.indexOf('\0') >= 0) {
      throw new FileApiException(400, "INVALID_PATH", "Path contains NUL");
    }
    Path parsed;
    try {
      parsed = Path.of(rawPath);
    } catch (RuntimeException invalid) {
      throw new FileApiException(400, "INVALID_PATH", "Invalid path syntax");
    }
    Path resolved = baseDir.resolve(parsed);
    Path name = resolved.getFileName();
    if (name == null || name.toString().equals(".") || name.toString().equals("..")) {
      throw new FileApiException(404, "NOT_A_FILE", "Path is a directory");
    }
    return resolved;
  }

  private static Path resolveTarget(Path candidate) {
    // Let the filesystem resolve link/.. in order. Keep the final component unfollowed.
    return resolveExistingDirectory(candidate.getParent()).resolve(candidate.getFileName());
  }

  private static Path resolveExistingDirectory(Path dir) {
    try {
      Path real = dir.toRealPath();
      if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
        throw new FileApiException(404, "NOT_A_DIRECTORY", "Parent directory not found");
      }
      return real;
    } catch (FileApiException api) {
      throw api;
    } catch (NoSuchFileException missing) {
      throw new FileApiException(404, "NOT_A_DIRECTORY", "Parent directory not found");
    } catch (IOException io) {
      throw new FileApiException(403, "ACCESS_DENIED", "Unable to access parent directory");
    }
  }

  private static void requireRegularFile(Path target) throws IOException {
    BasicFileAttributes attrs =
        Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink()) {
      throw new FileApiException(403, "ACCESS_DENIED", "Symlink target not allowed");
    }
    if (!attrs.isRegularFile()) {
      throw new FileApiException(404, "NOT_A_FILE", "Target is not a regular file");
    }
  }

  private record RawFile(String content, String sha256, boolean bom, Eol eol) {}

  private static RawFile readBoundedUtf8(Path real) {
    byte[] raw = readUpTo(real, MAX_FILE_BYTES);
    for (byte b : raw) {
      if (b == 0) {
        throw new FileApiException(415, "BINARY_FILE", "Binary files containing NUL are not editable");
      }
    }
    boolean bom =
        raw.length >= 3 && raw[0] == UTF8_BOM[0] && raw[1] == UTF8_BOM[1] && raw[2] == UTF8_BOM[2];
    int offset = bom ? 3 : 0;
    String decoded = decodeStrictUtf8(raw, offset, raw.length - offset);
    Eol eol = detectEol(decoded);
    String normalized = eol == Eol.CRLF ? decoded.replace("\r\n", "\n") : decoded;
    return new RawFile(normalized, sha256Hex(raw), bom, eol);
  }

  private static byte[] readUpTo(Path path, int maxBytes) {
    try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, maxBytes));
      byte[] buf = new byte[8192];
      int total = 0;
      int n;
      while ((n = in.read(buf)) != -1) {
        total += n;
        if (total > maxBytes) {
          throw new FileApiException(413, "PAYLOAD_TOO_LARGE", "File exceeds 1 MiB limit");
        }
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    } catch (FileApiException api) {
      throw api;
    } catch (IOException io) {
      throw new FileApiException(403, "ACCESS_DENIED", "Unable to read file");
    }
  }

  private static String decodeStrictUtf8(byte[] bytes, int off, int len) {
    CharsetDecoder decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    try {
      CharBuffer cb = decoder.decode(ByteBuffer.wrap(bytes, off, len));
      return cb.toString();
    } catch (CharacterCodingException invalid) {
      throw new FileApiException(415, "INVALID_UTF8", "File is not valid UTF-8");
    }
  }

  private static Eol detectEol(String text) {
    boolean hasLf = false;
    boolean hasCrlf = false;
    boolean hasLoneCr = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\r') {
        if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
          hasCrlf = true;
          i++;
        } else {
          hasLoneCr = true;
        }
      } else if (c == '\n') {
        hasLf = true;
      }
    }
    if (hasLoneCr || (hasLf && hasCrlf)) return Eol.MIXED;
    if (hasCrlf) return Eol.CRLF;
    if (hasLf) return Eol.LF;
    return Eol.NONE;
  }

  private static byte[] encodeWithFormat(String lfContent, boolean bom, Eol eol) {
    String outText = eol == Eol.CRLF ? lfContent.replace("\n", "\r\n") : lfContent;
    byte[] body = outText.getBytes(StandardCharsets.UTF_8);
    if (!bom) return body;
    byte[] withBom = new byte[UTF8_BOM.length + body.length];
    System.arraycopy(UTF8_BOM, 0, withBom, 0, UTF8_BOM.length);
    System.arraycopy(body, 0, withBom, UTF8_BOM.length, body.length);
    return withBom;
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest(bytes);
      char[] hex = new char[digest.length * 2];
      final char[] digits = "0123456789abcdef".toCharArray();
      for (int i = 0; i < digest.length; i++) {
        int v = digest[i] & 0xFF;
        hex[i * 2] = digits[v >>> 4];
        hex[i * 2 + 1] = digits[v & 0x0F];
      }
      return new String(hex);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  /** Strict RFC 8259 flat-object decoder for PUT /api/file (zero external dependencies). */
  static PutRequest parsePutRequest(byte[] rawBody) {
    String text;
    try {
      text = decodeStrictUtf8(rawBody, 0, rawBody.length);
    } catch (FileApiException badUtf8) {
      throw new FileApiException(400, "INVALID_FILE_REQUEST", "Request body is not valid UTF-8");
    }
    JsonCursor cur = new JsonCursor(text);
    cur.skipWs();
    cur.expect('{');
    cur.skipWs();
    if (cur.peek() == '}') {
      throw new FileApiException(400, "INVALID_FILE_REQUEST", "Empty request object");
    }

    boolean seenPath = false;
    boolean seenContent = false;
    boolean seenExpectedSha = false;
    boolean seenCreate = false;
    String path = null;
    String content = null;
    String expectedSha = null;
    boolean create = false;

    while (true) {
      cur.skipWs();
      String key = cur.readString();
      cur.skipWs();
      cur.expect(':');
      cur.skipWs();
      switch (key) {
        case "path" -> {
          if (seenPath) throw invalidReq("Duplicate key: path");
          seenPath = true;
          path = cur.readString();
        }
        case "content" -> {
          if (seenContent) throw invalidReq("Duplicate key: content");
          seenContent = true;
          content = cur.readString();
        }
        case "expectedSha256" -> {
          if (seenExpectedSha) throw invalidReq("Duplicate key: expectedSha256");
          seenExpectedSha = true;
          expectedSha = cur.readString();
        }
        case "create" -> {
          if (seenCreate) throw invalidReq("Duplicate key: create");
          seenCreate = true;
          create = cur.readBoolean();
        }
        default -> throw invalidReq("Unknown key");
      }
      cur.skipWs();
      char sep = cur.next();
      if (sep == '}') {
        break;
      }
      if (sep != ',') {
        throw invalidReq("Expected ',' or '}'");
      }
    }
    cur.skipWs();
    if (!cur.atEnd()) {
      throw invalidReq("Trailing data after JSON object");
    }
    if (!seenPath || !seenContent) {
      throw invalidReq("path and content are required");
    }
    if (create) {
      if (seenExpectedSha) {
        throw invalidReq("create=true must omit expectedSha256");
      }
    } else {
      if (!seenExpectedSha || !isLowerHex64(expectedSha)) {
        throw invalidReq("expectedSha256 must be 64 lowercase hex digits");
      }
    }
    return new PutRequest(path, content, expectedSha, create);
  }

  private static boolean isLowerHex64(String s) {
    if (s == null || s.length() != 64) return false;
    for (int i = 0; i < 64; i++) {
      char c = s.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
  }

  private static FileApiException invalidReq(String message) {
    return new FileApiException(400, "INVALID_FILE_REQUEST", message);
  }

  private static final class JsonCursor {
    private final String s;
    private int pos;

    JsonCursor(String s) {
      this.s = s;
    }

    boolean atEnd() {
      return pos >= s.length();
    }

    char peek() {
      if (atEnd()) throw invalidReq("Unexpected end of JSON");
      return s.charAt(pos);
    }

    char next() {
      if (atEnd()) throw invalidReq("Unexpected end of JSON");
      return s.charAt(pos++);
    }

    void skipWs() {
      while (pos < s.length()) {
        char c = s.charAt(pos);
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
          pos++;
        } else {
          break;
        }
      }
    }

    void expect(char expected) {
      if (next() != expected) {
        throw invalidReq("Expected '" + expected + "'");
      }
    }

    boolean readBoolean() {
      if (s.startsWith("true", pos)) {
        pos += 4;
        return true;
      }
      if (s.startsWith("false", pos)) {
        pos += 5;
        return false;
      }
      throw invalidReq("Expected boolean");
    }

    String readString() {
      expect('"');
      StringBuilder sb = new StringBuilder();
      while (true) {
        char c = next();
        if (c == '"') {
          break;
        }
        if (c < 0x20) {
          throw invalidReq("Unescaped control character in JSON string");
        }
        if (c == '\\') {
          char esc = next();
          switch (esc) {
            case '"' -> sb.append('"');
            case '\\' -> sb.append('\\');
            case '/' -> sb.append('/');
            case 'b' -> sb.append('\b');
            case 'f' -> sb.append('\f');
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case 'u' -> {
              if (pos + 4 > s.length()) throw invalidReq("Incomplete unicode escape");
              int codeUnit = 0;
              for (int i = 0; i < 4; i++) {
                int d = hexDigit(s.charAt(pos++));
                if (d < 0) throw invalidReq("Invalid unicode escape");
                codeUnit = (codeUnit << 4) | d;
              }
              sb.append((char) codeUnit);
            }
            default -> throw invalidReq("Invalid escape sequence");
          }
        } else {
          sb.append(c);
        }
      }
      String result = sb.toString();
      // Reject unpaired UTF-16 surrogates after decoding.
      for (int i = 0; i < result.length(); i++) {
        char ch = result.charAt(i);
        if (Character.isHighSurrogate(ch)) {
          if (i + 1 >= result.length() || !Character.isLowSurrogate(result.charAt(i + 1))) {
            throw invalidReq("Unpaired high surrogate");
          }
          i++;
        } else if (Character.isLowSurrogate(ch)) {
          throw invalidReq("Unpaired low surrogate");
        }
      }
      return result;
    }

    private static int hexDigit(char c) {
      if (c >= '0' && c <= '9') return c - '0';
      if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
      if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
      return -1;
    }
  }

  /** Full RFC 8259 string escaping covering quotes, backslash, and U+0000..U+001F. */
  static String escapeJsonFull(String value) {
    StringBuilder sb = new StringBuilder(value.length() + 16);
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\b' -> sb.append("\\b");
        case '\f' -> sb.append("\\f");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.toString();
  }
}
