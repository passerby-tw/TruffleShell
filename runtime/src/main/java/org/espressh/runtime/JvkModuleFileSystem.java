package org.espressh.runtime;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessMode;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.graalvm.polyglot.io.FileSystem;

/**
 * Strictly read-only per-Context Truffle FileSystem exposing only whitelisted virtual ESM modules
 * (and, for {@code Role.TSH_SCRIPT}, read-only relative {@code .js}/{@code .mjs} modules rooted at
 * the entry script's real parent directory).
 *
 * <p>Internal modules such as {@code jvk:_bootstrap}, {@code jvk:tsh-script}, {@code tsh:parser},
 * and {@code node:events} are readable only during Host bootstrap closure binding and are sealed
 * before user code executes (Invariant I-12, M2-SPEC §1.2).
 */
final class JvkModuleFileSystem implements FileSystem {
  static final String BOOTSTRAP_SPEC = "jvk:_bootstrap";

  private final String virtualModPrefix;
  private final String scriptVirtualRoot;
  private final Path moduleRoot;
  private final Map<String, byte[]> modules;
  private final Set<String> publicSpecsAfterSeal;
  private final Set<String> publicBareSpecs;
  private volatile boolean sealed;

  JvkModuleFileSystem(Map<String, String> modules) {
    this(modules, null, null, Set.of());
  }

  /**
   * Constructor for {@code Role.TSH_SCRIPT}: seals all non-public virtual modules after preload and
   * confines filesystem module loads to {@code moduleRoot} via a per-Context unguessable virtual
   * root prefix so absolute paths, {@code file://} URIs, {@code ..} escapes, symlinks outside
   * {@code moduleRoot}, and sibling prefix directories are all denied with {@code ACCESS_DENIED}.
   */
  JvkModuleFileSystem(
      Map<String, String> modules,
      Path moduleRoot,
      Set<String> publicSpecsAfterSeal,
      Set<String> publicBareSpecs) {
    String nonce = UUID.randomUUID().toString().replace("-", "");
    this.virtualModPrefix = "/__jvk_m_" + nonce + "__/";
    this.scriptVirtualRoot = "/__jvk_s_" + nonce + "__";
    this.moduleRoot = moduleRoot == null ? null : moduleRoot.toAbsolutePath().normalize();
    Map<String, byte[]> copy = new HashMap<>();
    modules.forEach((spec, source) -> copy.put(spec, source.getBytes(StandardCharsets.UTF_8)));
    this.modules = Map.copyOf(copy);
    this.publicSpecsAfterSeal =
        publicSpecsAfterSeal == null ? null : Set.copyOf(publicSpecsAfterSeal);
    this.publicBareSpecs = Set.copyOf(publicBareSpecs);
  }

  void sealBootstrap() {
    sealed = true;
  }

  /** Virtual path for loading the entry script inside {@code moduleRoot}. */
  String entryVirtualPath(Path realEntry) {
    if (moduleRoot == null) {
      throw new SecurityException("ACCESS_DENIED: No script module root configured");
    }
    Path rel = moduleRoot.relativize(realEntry);
    return scriptVirtualRoot + "/" + rel.toString().replace('\\', '/');
  }

  /** Rewrites internal virtual root prefixes back to the real {@code moduleRoot} in diagnostics. */
  String formatGuestText(String text) {
    if (text == null) return null;
    String out = text.replace(virtualModPrefix, "");
    if (moduleRoot != null) {
      out = out.replace(scriptVirtualRoot + "/", moduleRoot.toString() + "/");
    }
    return out;
  }

  static boolean hasAllowedScriptExtension(Path path) {
    if (path == null || path.getFileName() == null) return false;
    String name = path.getFileName().toString();
    return name.endsWith(".js") || name.endsWith(".mjs");
  }

  private boolean allowedVirtual(String spec) {
    if (!modules.containsKey(spec)) return false;
    if (!sealed) return true;
    if (BOOTSTRAP_SPEC.equals(spec)) return false;
    return publicSpecsAfterSeal == null || publicSpecsAfterSeal.contains(spec);
  }

  private String virtualKeyFor(Path path) {
    if (path == null) return null;
    String raw = path.normalize().toString();
    if (!raw.startsWith(virtualModPrefix)) return null;
    String spec = raw.substring(virtualModPrefix.length());
    return allowedVirtual(spec) ? spec : null;
  }

  private boolean isScriptVirtualPath(Path path) {
    if (moduleRoot == null || path == null) return false;
    String raw = path.normalize().toString();
    return raw.equals(scriptVirtualRoot) || raw.startsWith(scriptVirtualRoot + "/");
  }

  private Path resolveConfinedRealFile(Path virtualPath) throws IOException {
    if (moduleRoot == null || virtualPath == null) {
      throw new SecurityException("ACCESS_DENIED: Filesystem module access denied: " + virtualPath);
    }
    Path normalized = virtualPath.normalize();
    String raw = normalized.toString();
    if (!raw.startsWith(scriptVirtualRoot + "/")) {
      throw new SecurityException("ACCESS_DENIED: Module path escapes root: " + virtualPath);
    }
    String rel = raw.substring(scriptVirtualRoot.length() + 1);
    if (rel.isEmpty()) {
      throw new SecurityException("ACCESS_DENIED: Module path is a directory");
    }
    Path candidate = moduleRoot.resolve(rel).normalize();
    if (!candidate.getFileSystem().equals(moduleRoot.getFileSystem())
        || !candidate.startsWith(moduleRoot)) {
      throw new SecurityException("ACCESS_DENIED: Module path escapes root: " + rel);
    }
    if (!hasAllowedScriptExtension(candidate)) {
      throw new SecurityException("ACCESS_DENIED: Unsupported module extension: " + rel);
    }
    Path real;
    try {
      real = candidate.toRealPath();
    } catch (IOException missing) {
      throw new SecurityException("ACCESS_DENIED: Cannot resolve module: " + rel, missing);
    }
    if (!real.getFileSystem().equals(moduleRoot.getFileSystem())
        || !real.startsWith(moduleRoot)) {
      throw new SecurityException("ACCESS_DENIED: Module target escapes root: " + rel);
    }
    if (!hasAllowedScriptExtension(real)) {
      throw new SecurityException("ACCESS_DENIED: Unsupported module target extension: " + rel);
    }
    BasicFileAttributes attrs = Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
      throw new SecurityException("ACCESS_DENIED: Module target is not a regular file: " + rel);
    }
    return real;
  }

  @Override
  public Path parsePath(URI uri) {
    if (uri != null) {
      String scheme = uri.getScheme();
      String part = uri.getSchemeSpecificPart();
      if (("jvk".equals(scheme)
              || "node".equals(scheme)
              || "tsh".equals(scheme)
              || "tbox".equals(scheme))
          && part != null) {
        String spec = scheme + ":" + part;
        if (allowedVirtual(spec)) return Path.of(virtualModPrefix + spec);
      }
    }
    throw new SecurityException("ACCESS_DENIED: Blocked module URI: " + uri);
  }

  @Override
  public Path parsePath(String path) {
    if (path == null) {
      throw new SecurityException("ACCESS_DENIED: Null module path");
    }
    // Public bare module specifiers (e.g. "tsh")
    if (publicBareSpecs.contains(path) && allowedVirtual(path)) {
      return Path.of(virtualModPrefix + path);
    }
    // Internal bootstrap bare specs before seal (if any)
    if (!sealed && modules.containsKey(path) && !path.contains("/") && !path.contains("\\")) {
      return Path.of(virtualModPrefix + path);
    }
    if (moduleRoot != null) {
      // GraalJS queries parsePath("") for working directory during dynamic import()
      if (path.isEmpty()) {
        return Path.of(scriptVirtualRoot);
      }
      // Accept internal virtual script paths produced by our entry loader or TruffleFile.resolve
      if (path.equals(scriptVirtualRoot) || path.startsWith(scriptVirtualRoot + "/")) {
        Path p = Path.of(path).normalize();
        if (isScriptVirtualPath(p)) return p;
      }
      // Accept explicit relative specifiers (./ or ../) which TruffleFile resolves against importer
      if (path.startsWith("./") || path.startsWith("../")) {
        return Path.of(path);
      }
    }
    throw new SecurityException("ACCESS_DENIED: Direct filesystem or module access denied: " + path);
  }

  @Override
  public void checkAccess(Path path, Set<? extends AccessMode> modes, LinkOption... linkOptions)
      throws IOException {
    for (AccessMode mode : modes) {
      if (mode == AccessMode.WRITE) {
        throw new SecurityException("ACCESS_DENIED: Read-only module filesystem: " + path);
      }
    }
    if (virtualKeyFor(path) != null) return;
    if (isScriptVirtualPath(path)) {
      if (path.normalize().toString().equals(scriptVirtualRoot)) return;
      resolveConfinedRealFile(path);
      return;
    }
    throw new SecurityException("ACCESS_DENIED: Access denied: " + path);
  }

  @Override
  public void createDirectory(Path dir, FileAttribute<?>... attrs) {
    throw new SecurityException("ACCESS_DENIED: Read-only module filesystem");
  }

  @Override
  public void delete(Path path) {
    throw new SecurityException("ACCESS_DENIED: Read-only module filesystem");
  }

  @Override
  public SeekableByteChannel newByteChannel(
      Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
    for (OpenOption option : options) {
      if (option == StandardOpenOption.WRITE
          || option == StandardOpenOption.CREATE
          || option == StandardOpenOption.CREATE_NEW
          || option == StandardOpenOption.APPEND
          || option == StandardOpenOption.TRUNCATE_EXISTING
          || option == StandardOpenOption.DELETE_ON_CLOSE) {
        throw new SecurityException("ACCESS_DENIED: Write denied for module filesystem: " + path);
      }
    }
    String key = virtualKeyFor(path);
    if (key != null) {
      return new ReadOnlyByteChannel(modules.get(key));
    }
    if (isScriptVirtualPath(path)) {
      Path real = resolveConfinedRealFile(path);
      // Bind open directly to the verified real path and re-verify before returning bytes.
      byte[] bytes;
      try (SeekableByteChannel ch = Files.newByteChannel(real, StandardOpenOption.READ)) {
        long size = ch.size();
        if (size > 32L * 1024 * 1024) {
          throw new SecurityException("ACCESS_DENIED: Module exceeds size limit");
        }
        bytes = new byte[(int) size];
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
          if (ch.read(buf) < 0) break;
        }
      }
      Path rechecked = resolveConfinedRealFile(path);
      if (!rechecked.equals(real)) {
        throw new SecurityException("ACCESS_DENIED: Module target changed during read");
      }
      return new ReadOnlyByteChannel(bytes);
    }
    throw new SecurityException("ACCESS_DENIED: Open denied: " + path);
  }

  @Override
  public DirectoryStream<Path> newDirectoryStream(
      Path dir, DirectoryStream.Filter<? super Path> filter) {
    throw new SecurityException("ACCESS_DENIED: Directory listing denied");
  }

  @Override
  public Path toAbsolutePath(Path path) {
    if (virtualKeyFor(path) != null) return path.normalize();
    if (isScriptVirtualPath(path)) return path.normalize();
    throw new SecurityException("ACCESS_DENIED: Path resolution denied: " + path);
  }

  @Override
  public Path toRealPath(Path path, LinkOption... linkOptions) throws IOException {
    if (virtualKeyFor(path) != null) return path.normalize();
    if (isScriptVirtualPath(path)) {
      String raw = path.normalize().toString();
      if (raw.equals(scriptVirtualRoot)) return path.normalize();
      // Return virtual path mapped to canonical real relative location inside moduleRoot
      Path real = resolveConfinedRealFile(path);
      Path rel = moduleRoot.relativize(real);
      return Path.of(scriptVirtualRoot + "/" + rel.toString().replace('\\', '/'));
    }
    throw new SecurityException("ACCESS_DENIED: Path resolution denied: " + path);
  }

  @Override
  public Map<String, Object> readAttributes(
      Path path, String attributes, LinkOption... options) throws IOException {
    String key = virtualKeyFor(path);
    if (key != null) {
      return Map.of(
          "isRegularFile", true,
          "isDirectory", false,
          "isSymbolicLink", false,
          "size", (long) modules.get(key).length);
    }
    if (isScriptVirtualPath(path)) {
      String raw = path.normalize().toString();
      if (raw.equals(scriptVirtualRoot)) {
        return Map.of(
            "isRegularFile", false,
            "isDirectory", true,
            "isSymbolicLink", false,
            "size", 0L);
      }
      Path real = resolveConfinedRealFile(path);
      BasicFileAttributes attrs =
          Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      return Map.of(
          "isRegularFile", attrs.isRegularFile(),
          "isDirectory", false,
          "isSymbolicLink", false,
          "size", attrs.size());
    }
    throw new SecurityException("ACCESS_DENIED: Attributes denied: " + path);
  }

  private static final class ReadOnlyByteChannel implements SeekableByteChannel {
    private final byte[] data;
    private int position;
    private boolean open = true;

    ReadOnlyByteChannel(byte[] data) {
      this.data = data;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      if (!open) throw new IOException("Channel closed");
      if (position >= data.length) return -1;
      int count = Math.min(dst.remaining(), data.length - position);
      dst.put(data, position, count);
      position += count;
      return count;
    }

    @Override
    public int write(ByteBuffer src) {
      throw new UnsupportedOperationException("Read-only channel");
    }

    @Override
    public long position() {
      return position;
    }

    @Override
    public SeekableByteChannel position(long newPosition) {
      if (newPosition < 0 || newPosition > data.length)
        throw new IllegalArgumentException("Invalid position: " + newPosition);
      position = (int) newPosition;
      return this;
    }

    @Override
    public long size() {
      return data.length;
    }

    @Override
    public SeekableByteChannel truncate(long size) {
      throw new UnsupportedOperationException("Read-only channel");
    }

    @Override
    public boolean isOpen() {
      return open;
    }

    @Override
    public void close() {
      open = false;
    }
  }
}
