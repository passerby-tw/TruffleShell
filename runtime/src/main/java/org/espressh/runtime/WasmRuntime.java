package org.espressh.runtime;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

/**
 * Optional GraalWasm / WASI runtime ({@code jvk-wasm}) implementing {@link JvpRuntime}. Uses a
 * shared polyglot {@link Engine} with a bounded pre-parsed {@link Source} cache keyed by real path,
 * mtime, and file size, while giving every JVP its own isolated {@link Context} and WASI capability
 * boundaries.
 */
final class WasmRuntime implements JvpRuntime {
  static final String WASM = "wasm";
  static final String ENTRY = ":wasm";
  private static final String WASI_BUILTIN = "wasi_snapshot_preview1:wasi_snapshot_preview1";
  private static final int SOURCE_CACHE_LIMIT = 32;

  record Invocation(
      boolean versionOnly,
      Path modulePath,
      String programName,
      String exportFunction,
      List<String> arguments,
      List<String> mapDirs) {}

  private record SourceKey(Path realPath, long lastModifiedMillis, long size) {}

  private Engine engine;
  private boolean closed;
  private final Map<SourceKey, Source> sourceCache =
      Collections.synchronizedMap(
          new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<SourceKey, Source> eldest) {
              return size() > SOURCE_CACHE_LIMIT;
            }
          });

  static boolean isAvailable() {
    try (Engine probe =
        Engine.newBuilder()
            .useSystemProperties(false)
            .option("engine.WarnInterpreterOnly", "false")
            .build()) {
      return probe.getLanguages().containsKey(WASM);
    } catch (RuntimeException | LinkageError unavailable) {
      return false;
    }
  }

  @Override
  public String id() {
    return WASM;
  }

  @Override
  public synchronized Engine engine() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "WebAssembly runtime closed");
    if (engine == null) engine = newEngine();
    return engine;
  }

  synchronized Engine engineIfInitialized() {
    return engine;
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    sourceCache.clear();
    if (engine != null) {
      engine.close();
      engine = null;
    }
  }

  static Engine newEngine() {
    var created =
        Engine.newBuilder()
            .useSystemProperties(false)
            .option("engine.WarnInterpreterOnly", "false")
            .build();
    if (created.getLanguages().containsKey(WASM)) return created;
    created.close();
    throw new KernelException(
        ErrorCode.COMMAND_NOT_AVAILABLE, "WebAssembly runtime is not installed");
  }

  static Invocation parse(LaunchRequest request) {
    var words = request.argv();
    if (words.size() < 2) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR,
          "Use wasm --version or wasm [--dir=<dir>] [--func=<export>] <module.wasm> [args...]");
    }
    if (words.size() == 2 && words.get(1).equals("--version")) {
      return new Invocation(true, null, null, null, List.of(), List.of());
    }
    List<String> dirs = new ArrayList<>();
    String func = null;
    int i = 1;
    while (i < words.size()) {
      String opt = words.get(i);
      if (opt.equals("--version")) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "wasm --version does not accept additional arguments");
      }
      if (opt.startsWith("--dir=")) {
        String raw = opt.substring("--dir=".length());
        dirs.add(normalizeDirMapping(raw, request.cwd()));
        i++;
        continue;
      }
      if (opt.equals("--dir")) {
        if (i + 1 >= words.size()) {
          throw new KernelException(ErrorCode.CONFIG_ERROR, "wasm --dir requires a directory path");
        }
        dirs.add(normalizeDirMapping(words.get(i + 1), request.cwd()));
        i += 2;
        continue;
      }
      if (opt.startsWith("--func=")) {
        func = opt.substring("--func=".length());
        if (func.isEmpty()) {
          throw new KernelException(ErrorCode.CONFIG_ERROR, "wasm --func requires an export name");
        }
        i++;
        continue;
      }
      if (opt.equals("--func")) {
        if (i + 1 >= words.size() || words.get(i + 1).isEmpty()) {
          throw new KernelException(ErrorCode.CONFIG_ERROR, "wasm --func requires an export name");
        }
        func = words.get(i + 1);
        i += 2;
        continue;
      }
      if (opt.startsWith("-")) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Unsupported managed WebAssembly option: " + opt);
      }
      break;
    }
    if (i >= words.size()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Missing WebAssembly module path");
    }
    String rawModule = words.get(i);
    if (rawModule.isEmpty()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "WebAssembly module path must not be empty");
    }
    Path modulePath;
    try {
      modulePath = request.cwd().resolve(rawModule).toAbsolutePath().normalize();
    } catch (InvalidPathException invalid) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "Invalid WebAssembly module path: " + rawModule, invalid);
    }
    if (!Files.isRegularFile(modulePath) || !Files.isReadable(modulePath)) {
      throw new KernelException(
          ErrorCode.ENTRY_NOT_FOUND, "WebAssembly module not found: " + rawModule);
    }
    List<String> args = List.copyOf(words.subList(i + 1, words.size()));
    return new Invocation(false, modulePath, rawModule, func, args, List.copyOf(dirs));
  }

  private static String normalizeDirMapping(String raw, Path cwd) {
    if (raw.isEmpty() || raw.indexOf(',') >= 0) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid WASI --dir mapping: " + raw);
    }
    String virtualDir;
    String hostRaw;
    int sep = raw.indexOf("::");
    if (sep >= 0) {
      if (raw.indexOf("::", sep + 2) >= 0) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid WASI --dir mapping: " + raw);
      }
      virtualDir = raw.substring(0, sep);
      hostRaw = raw.substring(sep + 2);
      if (virtualDir.isEmpty() || hostRaw.isEmpty()) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid WASI --dir mapping: " + raw);
      }
    } else {
      virtualDir = raw;
      hostRaw = raw;
    }
    Path resolved;
    try {
      resolved = cwd.resolve(hostRaw).toAbsolutePath().normalize();
    } catch (InvalidPathException invalid) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "Invalid WASI directory path: " + hostRaw, invalid);
    }
    if (!Files.isDirectory(resolved)) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "WASI preopened directory does not exist: " + hostRaw);
    }
    String hostPath = resolved.toString();
    if (hostPath.indexOf(',') >= 0 || hostPath.contains("::")) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "WASI directory path contains unsupported delimiter: " + hostPath);
    }
    return virtualDir + "::" + hostPath;
  }

  private static String buildWasiMapDirs(Path cwd, List<String> explicitDirs) {
    List<String> mappings = new ArrayList<>(explicitDirs.size() + 1);
    Path normalizedCwd = cwd.toAbsolutePath().normalize();
    String cwdString = normalizedCwd.toString();
    if (Files.isDirectory(normalizedCwd) && cwdString.indexOf(',') < 0 && !cwdString.contains("::")) {
      mappings.add(".::" + cwdString);
    }
    mappings.addAll(explicitDirs);
    return String.join(",", mappings);
  }

  private Source cachedSource(Path modulePath) throws IOException {
    Path real = modulePath.toRealPath();
    BasicFileAttributes attrs = Files.readAttributes(real, BasicFileAttributes.class);
    SourceKey key = new SourceKey(real, attrs.lastModifiedTime().toMillis(), attrs.size());
    Source existing = sourceCache.get(key);
    if (existing != null) return existing;
    Source created =
        Source.newBuilder(WASM, real.toFile())
            .mimeType("application/wasm")
            .cached(true)
            .build();
    sourceCache.put(key, created);
    return created;
  }

  Launch prepare(Invocation invocation, LongConsumer attachForeground) {
    return new Launch(engine(), invocation, attachForeground);
  }

  final class Launch implements JvpRuntime.Launch {
    private final Engine sharedEngine;
    private final Invocation invocation;
    private final LongConsumer attachForeground;

    Launch(Engine sharedEngine, Invocation invocation, LongConsumer attachForeground) {
      this.sharedEngine = sharedEngine;
      this.invocation = invocation;
      this.attachForeground = attachForeground;
    }

    @Override
    public LongConsumer attachForeground() {
      return attachForeground;
    }

    @Override
    public Context create(ProcessRecord process, ProcessIo io, Object sys) {
      LaunchRequest request = process.request();
      var builder =
          Context.newBuilder(WASM)
              .engine(sharedEngine)
              .allowHostAccess(HostAccess.NONE)
              .allowHostClassLookup(name -> false)
              .allowNativeAccess(false)
              .allowCreateProcess(false)
              .allowCreateThread(false)
              .allowValueSharing(false)
              .allowEnvironmentAccess(EnvironmentAccess.NONE)
              .environment(request.environment())
              .useSystemExit(false)
              .currentWorkingDirectory(request.cwd())
              .allowIO(IOAccess.ALL)
              .option("wasm.Builtins", WASI_BUILTIN)
              .in(io.in())
              .out(io.out())
              .err(io.err());
      if (!invocation.versionOnly()) {
        String mapDirs = buildWasiMapDirs(request.cwd(), invocation.mapDirs());
        if (!mapDirs.isEmpty()) {
          builder.option("wasm.WasiMapDirs", mapDirs);
        }
        if (invocation.exportFunction() == null) {
          String[] wasiArgv = new String[invocation.arguments().size() + 1];
          wasiArgv[0] = invocation.programName();
          for (int i = 0; i < invocation.arguments().size(); i++) {
            wasiArgv[i + 1] = invocation.arguments().get(i);
          }
          builder.arguments(WASM, wasiArgv);
        }
      }
      return builder.build();
    }

    @Override
    public int run(Context context, ProcessRecord process, ProcessIo io, Object sys)
        throws IOException {
      if (invocation.versionOnly()) {
        var lang = sharedEngine.getLanguages().get(WASM);
        var out = new PrintWriter(io.out(), true, StandardCharsets.UTF_8);
        out.println(lang.getName() + " " + lang.getVersion());
        out.flush();
        return 0;
      }
      Source source = cachedSource(invocation.modulePath());
      Value module = context.eval(source);
      Value instance = module.canInstantiate() ? module.newInstance() : module;
      Value exports = instance.hasMember("exports") ? instance.getMember("exports") : instance;
      String target = invocation.exportFunction() != null ? invocation.exportFunction() : "_start";
      if (!exports.hasMember(target)) {
        throw new KernelException(
            ErrorCode.ENTRY_NOT_FOUND,
            invocation.exportFunction() != null
                ? "WebAssembly export not found: " + target
                : "WebAssembly module does not export _start; use --func=<export>");
      }
      Value fn = exports.getMember(target);
      if (!fn.canExecute()) {
        throw new KernelException(
            ErrorCode.ENTRY_NOT_FOUND, "WebAssembly export is not executable: " + target);
      }
      try {
        if (invocation.exportFunction() == null) {
          fn.executeVoid();
          return 0;
        }
        Object[] callArgs = parseFunctionArguments(invocation.arguments());
        Value result = fn.execute(callArgs);
        if (result != null && !result.isNull()) {
          var out = new PrintWriter(io.out(), true, StandardCharsets.UTF_8);
          out.println(result.toString());
          out.flush();
        }
        return 0;
      } catch (PolyglotException failure) {
        if (failure.isExit()) return failure.getExitStatus();
        throw failure;
      }
    }
  }

  private static Object[] parseFunctionArguments(List<String> args) {
    Object[] parsed = new Object[args.size()];
    for (int i = 0; i < args.size(); i++) {
      String raw = args.get(i);
      try {
        parsed[i] = Integer.parseInt(raw);
      } catch (NumberFormatException notInt) {
        try {
          parsed[i] = Long.parseLong(raw);
        } catch (NumberFormatException notLong) {
          try {
            parsed[i] = Double.parseDouble(raw);
          } catch (NumberFormatException notNumber) {
            throw new KernelException(
                ErrorCode.CONFIG_ERROR,
                "WebAssembly --func argument must be numeric: " + raw);
          }
        }
      }
    }
    return parsed;
  }
}
