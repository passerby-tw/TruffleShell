package org.espressh.runtime;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessMode;
import java.nio.file.DirectoryStream;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.graalvm.polyglot.io.FileSystem;

/**
 * Strictly read-only per-Context Truffle FileSystem exposing only whitelisted virtual ESM module
 * URIs (e.g., {@code jvk:init}, {@code jvk:shell}, {@code tsh:parser}, {@code node:path}). The
 * internal {@code jvk:_bootstrap} URI is readable only during Host bootstrap closure injection and
 * is permanently sealed before guest entry executes (Invariant I-12).
 */
final class JvkModuleFileSystem implements FileSystem {
  static final String BOOTSTRAP_SPEC = "jvk:_bootstrap";
  private static final String VIRTUAL_PREFIX = "/__jvk_mod__/";
  private final Map<String, byte[]> modules;
  private volatile boolean bootstrapSealed;

  JvkModuleFileSystem(Map<String, String> modules) {
    Map<String, byte[]> copy = new HashMap<>();
    modules.forEach((spec, source) -> copy.put(spec, source.getBytes(StandardCharsets.UTF_8)));
    this.modules = Map.copyOf(copy);
  }

  void sealBootstrap() {
    bootstrapSealed = true;
  }

  private boolean allowed(String spec) {
    if (!modules.containsKey(spec)) return false;
    return !bootstrapSealed || !BOOTSTRAP_SPEC.equals(spec);
  }

  private String keyFor(Path path) {
    if (path == null) return null;
    String raw = path.toString();
    if (!raw.startsWith(VIRTUAL_PREFIX)) return null;
    String spec = raw.substring(VIRTUAL_PREFIX.length());
    return allowed(spec) ? spec : null;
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
        if (allowed(spec)) return Path.of(VIRTUAL_PREFIX + spec);
      }
    }
    throw new SecurityException("Blocked module URI: " + uri);
  }

  @Override
  public Path parsePath(String path) {
    throw new SecurityException("Direct filesystem access denied: " + path);
  }

  @Override
  public void checkAccess(Path path, Set<? extends AccessMode> modes, LinkOption... linkOptions)
      throws IOException {
    if (keyFor(path) == null) throw new SecurityException("Access denied: " + path);
    for (AccessMode mode : modes) {
      if (mode == AccessMode.WRITE) throw new SecurityException("Read-only module: " + path);
    }
  }

  @Override
  public void createDirectory(Path dir, FileAttribute<?>... attrs) {
    throw new SecurityException("Read-only virtual module filesystem");
  }

  @Override
  public void delete(Path path) {
    throw new SecurityException("Read-only virtual module filesystem");
  }

  @Override
  public SeekableByteChannel newByteChannel(
      Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
    String key = keyFor(path);
    if (key == null) throw new SecurityException("Open denied: " + path);
    for (OpenOption option : options) {
      if (option == StandardOpenOption.WRITE
          || option == StandardOpenOption.CREATE
          || option == StandardOpenOption.CREATE_NEW
          || option == StandardOpenOption.APPEND
          || option == StandardOpenOption.TRUNCATE_EXISTING
          || option == StandardOpenOption.DELETE_ON_CLOSE) {
        throw new SecurityException("Write denied for virtual module: " + key);
      }
    }
    return new ReadOnlyByteChannel(modules.get(key));
  }

  @Override
  public DirectoryStream<Path> newDirectoryStream(
      Path dir, DirectoryStream.Filter<? super Path> filter) {
    throw new SecurityException("Directory listing denied");
  }

  @Override
  public Path toAbsolutePath(Path path) {
    if (keyFor(path) != null) return path;
    throw new SecurityException("Path resolution denied: " + path);
  }

  @Override
  public Path toRealPath(Path path, LinkOption... linkOptions) {
    if (keyFor(path) != null) return path;
    throw new SecurityException("Path resolution denied: " + path);
  }

  @Override
  public Map<String, Object> readAttributes(
      Path path, String attributes, LinkOption... options) {
    String key = keyFor(path);
    if (key == null) throw new SecurityException("Attributes denied: " + path);
    return Map.of(
        "isRegularFile", true,
        "isDirectory", false,
        "isSymbolicLink", false,
        "size", (long) modules.get(key).length);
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
