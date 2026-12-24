package org.espressh.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import org.espressh.core.BootResources;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.espressh.runtime.nodelibs.LibNode;
import org.espressh.runtime.nodelibs.LibNodeCore;
import org.espressh.runtime.nodelibs.NodeHostLoop;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.ByteSequence;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

/**
 * Pure ECMAScript runtime ({@code jvk-js}) + {@code NodeLibs} ({@code libnode} / {@code
 * libnodecore}) host for {@code TBox} ({@code tbox:init}, {@code tbox:tsh}, {@code tbox:ps}, {@code
 * tbox:top}, {@code tbox:shutdown}, plus compatible {@code js:init}/{@code js:tsh}/{@code js:esh})
 * and isolated foreground {@code js} scripts. All system and NodeLibs primitives are injected via
 * zero-global closure binding (Invariant I-12) over a per-Context sealed {@link
 * JvkModuleFileSystem}.
 */
final class JavaScriptRuntime implements JvpRuntime {
  static final String JS = "js";
  static final String TBOX_INIT_ENTRY = "tbox:init";
  static final String TBOX_SHELL_ENTRY = "tbox:tsh";
  static final String TBOX_SCRIPT_ENTRY = "tbox:script";
  static final String TBOX_PS_ENTRY = "tbox:ps";
  static final String TBOX_TOP_ENTRY = "tbox:top";
  static final String TBOX_SHUTDOWN_ENTRY = "tbox:shutdown";
  static final String TBOX_ECHO_ENTRY = "tbox:echo";
  static final String TBOX_PWD_ENTRY = "tbox:pwd";
  static final String LEGACY_INIT_ENTRY = "js:init";
  static final String LEGACY_SHELL_ENTRY = "js:tsh";
  static final String LEGACY_ESH_ENTRY = "js:esh";
  private static final Set<String> TBOX_APPLETS = Set.of("ps", "top", "shutdown", "echo", "pwd");

  static final String INIT_RESOURCE = "META-INF/truffleshell/tbox/init.js";
  static final String SHELL_RESOURCE = "META-INF/truffleshell/tbox/tsh.js";
  static final String TBOX_RESOURCE = "META-INF/truffleshell/tbox/tbox.js";
  private static final String TBOX_PS_RESOURCE = "META-INF/truffleshell/tbox/ps.js";
  private static final String TBOX_TOP_RESOURCE = "META-INF/truffleshell/tbox/top.js";
  private static final String TBOX_SHUTDOWN_RESOURCE = "META-INF/truffleshell/tbox/shutdown.js";
  private static final String TBOX_ECHO_RESOURCE = "META-INF/truffleshell/tbox/echo.js";
  private static final String TBOX_PWD_RESOURCE = "META-INF/truffleshell/tbox/pwd.js";

  private static final String JVK_BOOTSTRAP_MODULE =
      "META-INF/truffleshell/modules/jvk-bootstrap.mjs";
  private static final String JVK_INIT_MODULE = "META-INF/truffleshell/modules/jvk-init.mjs";
  private static final String JVK_SHELL_MODULE = "META-INF/truffleshell/modules/jvk-shell.mjs";
  private static final String JVK_TBOX_MODULE = "META-INF/truffleshell/modules/jvk-tbox.mjs";
  private static final String JVK_TSH_CORE_MODULE =
      "META-INF/truffleshell/modules/jvk-tsh-core.mjs";
  private static final String TSH_PUBLIC_MODULE = "META-INF/truffleshell/modules/tsh.mjs";
  private static final String TSH_PARSER_MODULE = "META-INF/truffleshell/modules/tsh-parser.mjs";
  private static final String DENO_PARSER_WASM_RESOURCE =
      "META-INF/truffleshell/wasm/deno_task_shell.wasm";

  private static final Source BIND_BRIDGE_SOURCE =
      Source.newBuilder(
              JS,
              "import { __bind, __seal } from 'jvk:_bootstrap'; export { __bind, __seal };",
              "jvk-bind.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();
  private static final Source PREIMPORT_INIT =
      Source.newBuilder(JS, "import 'jvk:init';", "jvk-preload-init.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();
  private static final Source PREIMPORT_SHELL =
      Source.newBuilder(JS, "import 'jvk:shell'; import 'tsh:parser';", "jvk-preload-shell.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();
  private static final Source PREIMPORT_TBOX =
      Source.newBuilder(
              JS,
              "import 'jvk:tbox'; import 'node:timers'; import 'node:process';",
              "jvk-preload-tbox.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();
  private static final Source PREIMPORT_TSH_SCRIPT =
      Source.newBuilder(
              JS,
              "import 'tsh:parser'; import 'node:timers'; import 'node:process'; "
                  + "import 'node:path'; import 'tsh'; "
                  + "import { __runCommandLine } from 'jvk:tsh-core'; "
                  + "export function runScriptFile(spec, onSuccess, onError) { "
                  + "  Promise.resolve().then(() => import(spec)).then(() => onSuccess(0), (err) => onError(err)); "
                  + "} "
                  + "export function runCommandText(cmd, onSuccess, onError) { "
                  + "  __runCommandLine(cmd).then((code) => onSuccess(code), (err) => onError(err)); "
                  + "}",
              "jvk-preload-tsh-script.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();

  private static final LibNode LIB_NODE = new LibNode();
  private static final LibNodeCore LIB_NODE_CORE_META = new LibNodeCore(List.of());
  private static final String JVK_BOOTSTRAP_SOURCE = loadResource(JVK_BOOTSTRAP_MODULE);
  private static final String JVK_INIT_SOURCE = loadResource(JVK_INIT_MODULE);
  private static final String JVK_SHELL_SOURCE = loadResource(JVK_SHELL_MODULE);
  private static final String JVK_TBOX_SOURCE = loadResource(JVK_TBOX_MODULE);
  private static final String JVK_TSH_CORE_SOURCE = loadResource(JVK_TSH_CORE_MODULE);
  private static final String TSH_PUBLIC_SOURCE = loadResource(TSH_PUBLIC_MODULE);
  private static final String TSH_PARSER_SOURCE = loadResource(TSH_PARSER_MODULE);
  private static final String TBOX_PS_SOURCE = loadResource(TBOX_PS_RESOURCE);
  private static final String TBOX_TOP_SOURCE = loadResource(TBOX_TOP_RESOURCE);
  private static final String TBOX_SHUTDOWN_SOURCE = loadResource(TBOX_SHUTDOWN_RESOURCE);
  private static final String TBOX_ECHO_SOURCE = loadResource(TBOX_ECHO_RESOURCE);
  private static final String TBOX_PWD_SOURCE = loadResource(TBOX_PWD_RESOURCE);
  private static final Source DENO_PARSER_WASM_SOURCE =
      loadOptionalWasmSource(DENO_PARSER_WASM_RESOURCE, "jar:truffleshell/wasm/deno_task_shell.wasm");

  private static final Source INIT_SOURCE =
      Source.newBuilder(JS, loadResource(INIT_RESOURCE), "jar:truffleshell/tbox/init.js")
          .mimeType("application/javascript+module")
          .buildLiteral();
  private static final Source SHELL_SOURCE =
      Source.newBuilder(JS, loadResource(SHELL_RESOURCE), "jar:truffleshell/tbox/tsh.js")
          .mimeType("application/javascript+module")
          .buildLiteral();
  private static final Source TBOX_SOURCE =
      Source.newBuilder(JS, loadResource(TBOX_RESOURCE), "jar:truffleshell/tbox/tbox.js")
          .mimeType("application/javascript+module")
          .buildLiteral();

  private static final Map<String, String> INIT_MODULES = buildInitModules();
  private static final Map<String, String> SHELL_MODULES = buildShellModules();
  private static final Map<String, String> TBOX_APPLET_MODULES = buildTboxAppletModules();
  private static final Map<String, String> TSH_SCRIPT_MODULES = buildTshScriptModules();
  private static final Set<String> TSH_SCRIPT_PUBLIC_SPECS =
      Set.of("tsh", "node:path", "node:timers", "node:process");
  private static final Set<String> TSH_SCRIPT_PUBLIC_BARE = Set.of("tsh");

  private static Map<String, String> buildInitModules() {
    Map<String, String> m = new HashMap<>(LIB_NODE.modules());
    m.put(JvkModuleFileSystem.BOOTSTRAP_SPEC, JVK_BOOTSTRAP_SOURCE);
    m.put("jvk:init", JVK_INIT_SOURCE);
    return Map.copyOf(m);
  }

  private static Map<String, String> buildShellModules() {
    Map<String, String> m = new HashMap<>(LIB_NODE.modules());
    m.put(JvkModuleFileSystem.BOOTSTRAP_SPEC, JVK_BOOTSTRAP_SOURCE);
    m.put("jvk:shell", JVK_SHELL_SOURCE);
    m.put("tsh:parser", TSH_PARSER_SOURCE);
    return Map.copyOf(m);
  }

  private static Map<String, String> buildTboxAppletModules() {
    Map<String, String> m = new HashMap<>(LIB_NODE.modules());
    m.putAll(LIB_NODE_CORE_META.modules());
    m.put(JvkModuleFileSystem.BOOTSTRAP_SPEC, JVK_BOOTSTRAP_SOURCE);
    m.put("jvk:tbox", JVK_TBOX_SOURCE);
    m.put("tbox:ps", TBOX_PS_SOURCE);
    m.put("tbox:top", TBOX_TOP_SOURCE);
    m.put("tbox:shutdown", TBOX_SHUTDOWN_SOURCE);
    m.put("tbox:echo", TBOX_ECHO_SOURCE);
    m.put("tbox:pwd", TBOX_PWD_SOURCE);
    return Map.copyOf(m);
  }

  private static Map<String, String> buildTshScriptModules() {
    Map<String, String> m = new HashMap<>(LIB_NODE.modules());
    m.putAll(LIB_NODE_CORE_META.modules());
    m.put(JvkModuleFileSystem.BOOTSTRAP_SPEC, JVK_BOOTSTRAP_SOURCE);
    m.put("tsh:parser", TSH_PARSER_SOURCE);
    m.put("jvk:tsh-core", JVK_TSH_CORE_SOURCE);
    m.put("tsh", TSH_PUBLIC_SOURCE);
    return Map.copyOf(m);
  }

  enum Role {
    SCRIPT,
    INIT,
    SHELL,
    TBOX_APPLET,
    TSH_SCRIPT
  }

  record Invocation(
      Role role,
      String code,
      Path file,
      String appletName,
      List<String> arguments,
      Path bootArtifact) {}

  private Engine engine;
  private boolean closed;

  static boolean isAvailable() {
    try (Engine probe =
        Engine.newBuilder()
            .useSystemProperties(false)
            .option("engine.WarnInterpreterOnly", "false")
            .build()) {
      return probe.getLanguages().containsKey(JS);
    } catch (RuntimeException | LinkageError unavailable) {
      return false;
    }
  }

  static boolean isInitEntry(String entry) {
    return TBOX_INIT_ENTRY.equals(entry) || LEGACY_INIT_ENTRY.equals(entry);
  }

  static boolean isShellEntry(String entry) {
    return TBOX_SHELL_ENTRY.equals(entry)
        || LEGACY_SHELL_ENTRY.equals(entry)
        || LEGACY_ESH_ENTRY.equals(entry);
  }

  static boolean isScriptEntry(String entry) {
    return TBOX_SCRIPT_ENTRY.equals(entry);
  }

  static boolean isTboxAppletEntry(String entry) {
    if (entry == null || !entry.startsWith("tbox:")) return false;
    return TBOX_APPLETS.contains(entry.substring("tbox:".length()));
  }

  synchronized Engine engineIfInitialized() {
    return engine;
  }

  @Override
  public String id() {
    return JS;
  }

  @Override
  public synchronized Engine engine() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "JavaScript runtime closed");
    if (engine == null) engine = newEngine();
    return engine;
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    if (engine != null) {
      engine.close();
      engine = null;
    }
  }

  static Invocation parse(LaunchRequest request) {
    var words = request.argv();
    if (words.size() >= 3 && words.get(1).equals("-e")) {
      return new Invocation(
          Role.SCRIPT,
          words.get(2),
          null,
          null,
          List.copyOf(words.subList(3, words.size())),
          null);
    }
    if (words.size() >= 2 && !words.get(1).startsWith("-") && words.get(1).endsWith(".js")) {
      try {
        return new Invocation(
            Role.SCRIPT,
            null,
            request.cwd().resolve(words.get(1)),
            null,
            List.copyOf(words.subList(2, words.size())),
            null);
      } catch (InvalidPathException failure) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Invalid JavaScript script path", failure);
      }
    }
    throw new KernelException(
        ErrorCode.CONFIG_ERROR, "Use js -e <code> or js <script.js> [args...]");
  }

  static Invocation systemInvocation(Role role, LaunchRequest request, Path bootArtifact) {
    if (role != Role.INIT && role != Role.SHELL)
      throw new IllegalArgumentException("Expected INIT or SHELL role");
    if (role == Role.INIT) {
      List<String> args =
          request.argv().size() > 1
              ? List.copyOf(request.argv().subList(1, request.argv().size()))
              : List.of();
      // Validate one-shot init arguments upfront (interactive has 0 args).
      if (!args.isEmpty()) {
        if ("-c".equals(args.get(0))) {
          if (args.size() != 2) {
            throw new KernelException(
                ErrorCode.CONFIG_ERROR, "init -c requires exactly one command string");
          }
        } else if ("--file".equals(args.get(0))) {
          if (args.size() < 2) {
            throw new KernelException(
                ErrorCode.CONFIG_ERROR, "init --file requires a script path");
          }
        } else {
          throw new KernelException(ErrorCode.CONFIG_ERROR, "Unsupported init arguments");
        }
      }
      return new Invocation(role, null, null, null, args, Objects.requireNonNull(bootArtifact));
    }
    if (role == Role.SHELL && request.argv().size() != 1)
      throw new KernelException(ErrorCode.CONFIG_ERROR, "tsh does not accept arguments");
    return new Invocation(role, null, null, null, List.of(), Objects.requireNonNull(bootArtifact));
  }

  static Invocation tshScriptInvocation(LaunchRequest request, Path bootArtifact) {
    var words = request.argv();
    if (words.size() < 3 || !isScriptEntry(words.get(0))) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid tbox:script invocation");
    }
    String mode = words.get(1);
    if ("-c".equals(mode)) {
      if (words.size() != 3) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "tsh -c requires exactly one command string");
      }
      return new Invocation(
          Role.TSH_SCRIPT, words.get(2), null, null, List.of(), Objects.requireNonNull(bootArtifact));
    }
    if ("--file".equals(mode)) {
      Path rawPath;
      try {
        rawPath = request.cwd().resolve(words.get(2)).normalize();
      } catch (InvalidPathException invalid) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid script path: " + words.get(2), invalid);
      }
      if (!JvkModuleFileSystem.hasAllowedScriptExtension(rawPath)) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR,
            "Unsupported script extension (M2 accepts .js and .mjs only): " + words.get(2));
      }
      Path realPath;
      try {
        realPath = rawPath.toRealPath();
      } catch (IOException missing) {
        throw new KernelException(
            ErrorCode.ENTRY_NOT_FOUND, "Script file not found: " + words.get(2), missing);
      }
      if (!Files.isRegularFile(realPath) || !Files.isReadable(realPath)) {
        throw new KernelException(
            ErrorCode.ENTRY_NOT_FOUND, "Script is not a readable regular file: " + words.get(2));
      }
      if (!JvkModuleFileSystem.hasAllowedScriptExtension(realPath)) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR,
            "Unsupported script target extension (M2 accepts .js and .mjs only): " + realPath);
      }
      List<String> scriptArgs = List.copyOf(words.subList(3, words.size()));
      return new Invocation(
          Role.TSH_SCRIPT, null, realPath, null, scriptArgs, Objects.requireNonNull(bootArtifact));
    }
    throw new KernelException(ErrorCode.CONFIG_ERROR, "Unsupported tbox:script mode: " + mode);
  }

  static Invocation tboxAppletInvocation(LaunchRequest request, Path bootArtifact) {
    String entry = request.argv().get(0);
    if (!isTboxAppletEntry(entry)) {
      throw new KernelException(ErrorCode.ENTRY_NOT_FOUND, "Unknown TBox applet: " + entry);
    }
    String applet = entry.substring("tbox:".length());
    List<String> args =
        request.argv().size() > 1
            ? List.copyOf(request.argv().subList(1, request.argv().size()))
            : List.of();
    return new Invocation(
        Role.TBOX_APPLET, null, null, applet, args, Objects.requireNonNull(bootArtifact));
  }

  Launch prepare(Invocation invocation, LongConsumer attachForeground) {
    return new Launch(engine(), invocation, attachForeground);
  }

  static Engine newEngine() {
    var created =
        Engine.newBuilder()
            .useSystemProperties(false)
            .option("engine.WarnInterpreterOnly", "false")
            .build();
    if (created.getLanguages().containsKey(JS)) return created;
    created.close();
    throw new KernelException(
        ErrorCode.COMMAND_NOT_AVAILABLE, "JavaScript runtime is not installed");
  }

  final class Launch implements JvpRuntime.Launch {
    private final Engine sharedEngine;
    private final Invocation invocation;
    private final LongConsumer attachForeground;
    private volatile JvkModuleFileSystem moduleFs;
    private volatile NodeHostLoop hostLoop;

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
    public void abort() {
      NodeHostLoop loop = hostLoop;
      if (loop != null) loop.close();
    }

    @Override
    public Context create(ProcessRecord process, ProcessIo io, Object sys) {
      boolean wasmParser =
          (invocation.role() == Role.SHELL || invocation.role() == Role.TSH_SCRIPT)
              && DENO_PARSER_WASM_SOURCE != null
              && sharedEngine.getLanguages().containsKey(WasmRuntime.WASM);
      var builder =
          (wasmParser ? Context.newBuilder(JS, WasmRuntime.WASM) : Context.newBuilder(JS))
              .engine(sharedEngine)
              .allowHostAccess(HostAccess.NONE)
              .allowHostClassLookup(name -> false)
              .allowNativeAccess(false)
              .allowCreateProcess(false)
              .allowCreateThread(false)
              .allowValueSharing(false)
              .allowEnvironmentAccess(EnvironmentAccess.NONE)
              .useSystemExit(false)
              .arguments(JS, invocation.arguments().toArray(String[]::new))
              .in(io.in())
              .out(io.out())
              .err(io.err());
      switch (invocation.role()) {
        case SCRIPT -> builder.allowIO(IOAccess.NONE);
        case INIT -> {
          JvkModuleFileSystem fs = new JvkModuleFileSystem(INIT_MODULES);
          moduleFs = fs;
          builder
              .option("js.esm-eval-returns-exports", "true")
              .allowIO(IOAccess.newBuilder().fileSystem(fs).build());
        }
        case SHELL -> {
          JvkModuleFileSystem fs = new JvkModuleFileSystem(SHELL_MODULES);
          moduleFs = fs;
          builder
              .option("js.esm-eval-returns-exports", "true")
              .allowIO(IOAccess.newBuilder().fileSystem(fs).build());
        }
        case TBOX_APPLET -> {
          JvkModuleFileSystem fs = new JvkModuleFileSystem(TBOX_APPLET_MODULES);
          moduleFs = fs;
          builder
              .option("js.esm-eval-returns-exports", "true")
              .allowIO(IOAccess.newBuilder().fileSystem(fs).build());
        }
        case TSH_SCRIPT -> {
          Path moduleRoot = invocation.file() != null ? invocation.file().getParent() : null;
          JvkModuleFileSystem fs =
              new JvkModuleFileSystem(
                  TSH_SCRIPT_MODULES,
                  moduleRoot,
                  TSH_SCRIPT_PUBLIC_SPECS,
                  TSH_SCRIPT_PUBLIC_BARE);
          moduleFs = fs;
          builder
              .option("js.esm-eval-returns-exports", "true")
              .option("js.unhandled-rejections", "throw")
              .allowIO(IOAccess.newBuilder().fileSystem(fs).build());
        }
      }
      return builder.build();
    }

    @Override
    public int run(Context context, ProcessRecord process, ProcessIo io, Object sys)
        throws IOException {
      return switch (invocation.role()) {
        case SCRIPT -> {
          var source =
              invocation.file() == null
                  ? Source.newBuilder(JS, invocation.code(), "<command>").buildLiteral()
                  : Source.newBuilder(JS, invocation.file().toFile()).cached(false).build();
          context.eval(source);
          yield 0;
        }
        case INIT -> {
          if (!(sys instanceof JvkProcessApi api))
            throw new KernelException(
                ErrorCode.ACCESS_DENIED, "Init bridge requires JvkProcessApi");
          int[] initExitCode = {0};
          bootstrapClosure(
              context,
              moduleFs,
              PREIMPORT_INIT,
              Map.of(
                  "default",
                  initBridge(
                      process.request(),
                      api,
                      invocation.bootArtifact(),
                      invocation.arguments(),
                      initExitCode)));
          context.eval(INIT_SOURCE);
          yield initExitCode[0];
        }
        case SHELL -> {
          if (!(sys instanceof JvkProcessApi api) || !api.shellCaller())
            throw new KernelException(
                ErrorCode.ACCESS_DENIED, "Shell bridge requires shell JvkProcessApi");
          bootstrapClosure(
              context,
              moduleFs,
              PREIMPORT_SHELL,
              Map.of(
                  "default", shellBridge(process.request(), io, api),
                  "parser", wasmParserBridge(context)));
          context.eval(SHELL_SOURCE);
          yield 0;
        }
        case TBOX_APPLET -> {
          if (!(sys instanceof JvkProcessApi api))
            throw new KernelException(
                ErrorCode.ACCESS_DENIED, "TBox bridge requires JvkProcessApi");
          List<String> nodeArgv = new ArrayList<>(invocation.arguments().size() + 2);
          nodeArgv.add("tbox");
          nodeArgv.add(invocation.appletName());
          nodeArgv.addAll(invocation.arguments());
          try (var loop =
                  new NodeHostLoop(process.request().cwd(), process.request().environment(), io);
              var nodeCore = new LibNodeCore(nodeArgv)) {
            hostLoop = loop;
            ProxyObject coreBridge = nodeCore.bridge(loop);
            bootstrapClosure(
                context,
                moduleFs,
                PREIMPORT_TBOX,
                Map.of(
                    "tbox", tboxBridge(invocation, api),
                    "timers", coreBridge,
                    "process", coreBridge));
            context.eval(TBOX_SOURCE);
            yield loop.drainUntilDone();
          } finally {
            hostLoop = null;
          }
        }
        case TSH_SCRIPT -> {
          if (!(sys instanceof JvkProcessApi api) || !api.scriptCaller())
            throw new KernelException(
                ErrorCode.ACCESS_DENIED, "Script bridge requires script JvkProcessApi");
          List<String> nodeArgv = new ArrayList<>(invocation.arguments().size() + 2);
          nodeArgv.add("tsh");
          if (invocation.file() != null) {
            nodeArgv.add(invocation.file().toString());
          } else {
            nodeArgv.add("-c");
          }
          nodeArgv.addAll(invocation.arguments());
          try (var loop =
                  new NodeHostLoop(process.request().cwd(), process.request().environment(), io);
              var nodeCore = new LibNodeCore(nodeArgv)) {
            hostLoop = loop;
            api.bindScriptLoop(loop);
            ProxyObject coreBridge = nodeCore.bridge(loop);
            Value entryExports =
                bootstrapClosureWithExports(
                    context,
                    moduleFs,
                    PREIMPORT_TSH_SCRIPT,
                    Map.of(
                        "script", scriptBridge(process.request(), invocation, api),
                        "parser", wasmParserBridge(context),
                        "timers", coreBridge,
                        "process", coreBridge));
            int[] entryCode = {0};
            boolean[] entryFailed = {false};
            loop.ref();
            ProxyExecutable onSuccess =
                args -> {
                  if (args.length > 0 && args[0].fitsInInt()) {
                    entryCode[0] = args[0].asInt();
                  }
                  loop.unref();
                  return null;
                };
            ProxyExecutable onError =
                args -> {
                  if (loop.exitRequested()) {
                    loop.unref();
                    return null;
                  }
                  entryFailed[0] = true;
                  String diag = args.length > 0 ? formatGuestError(args[0], moduleFs) : "Script error";
                  writeGuestError(io, diag);
                  loop.requestExit(1);
                  loop.unref();
                  return null;
                };
            try {
              if (invocation.file() != null) {
                String virtualEntry = moduleFs.entryVirtualPath(invocation.file());
                entryExports
                    .getMember("runScriptFile")
                    .executeVoid(virtualEntry, onSuccess, onError);
              } else {
                entryExports
                    .getMember("runCommandText")
                    .executeVoid(invocation.code(), onSuccess, onError);
              }
              int loopCode = loop.drainUntilDone();
              if (loop.exitRequested()) yield loopCode;
              yield entryFailed[0] ? 1 : entryCode[0];
            } catch (org.graalvm.polyglot.PolyglotException pe) {
              if (pe.isCancelled() || pe.isExit()) throw pe;
              if (loop.exitRequested()) yield loop.exitCode();
              String diag = formatPolyglotError(pe, moduleFs);
              writeGuestError(io, diag);
              yield 1;
            }
          } finally {
            api.bindScriptLoop(null);
            hostLoop = null;
          }
        }
      };
    }
  }

  /**
   * Invariant I-12 zero-global closure injection: binds each named bridge directly into the
   * private {@code jvk:_bootstrap} closure, preloads the role/NodeLibs modules so they consume
   * their one-shot handles, and permanently seals {@code jvk:_bootstrap} before guest entry runs.
   * Nothing is ever attached to {@code globalThis}.
   */
  private static void bootstrapClosure(
      Context context,
      JvkModuleFileSystem fs,
      Source preimport,
      Map<String, ProxyObject> bridges) {
    bootstrapClosureWithExports(context, fs, preimport, bridges);
  }

  private static Value bootstrapClosureWithExports(
      Context context,
      JvkModuleFileSystem fs,
      Source preimport,
      Map<String, ProxyObject> bridges) {
    Value sealFn = null;
    try {
      Value exports = context.eval(BIND_BRIDGE_SOURCE);
      Value bindFn = exports.getMember("__bind");
      sealFn = exports.getMember("__seal");
      for (var entry : bridges.entrySet()) {
        bindFn.execute(entry.getKey(), entry.getValue());
      }
      return context.eval(preimport);
    } finally {
      if (sealFn != null) {
        try {
          sealFn.executeVoid();
        } catch (RuntimeException ignored) {
          // Context may already be cancelling; FileSystem seal below still enforces closure.
        }
      }
      if (fs != null) fs.sealBootstrap();
    }
  }

  private static ProxyObject tboxBridge(Invocation invocation, JvkProcessApi api) {
    Map<String, Object> members = new LinkedHashMap<>();
    members.put("appletName", (ProxyExecutable) args -> invocation.appletName());
    members.put(
        "appletArgs",
        (ProxyExecutable)
            args -> ProxyArray.fromList(List.copyOf(invocation.arguments())));
    members.put("processList", delegateMember(api, "processList"));
    members.put("requestShutdown", delegateMember(api, "requestShutdown"));
    return ProxyObject.fromMap(members);
  }

  private static ProxyObject initBridge(
      LaunchRequest request,
      JvkProcessApi api,
      Path bootArtifact,
      List<String> initArgs,
      int[] exitCodeHolder) {
    Map<String, Object> members = new LinkedHashMap<>();
    members.put(
        "readBootResource",
        (ProxyExecutable)
            args -> {
              if (args.length != 1 || !args[0].isString())
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "readBootResource requires a logical path string");
              String logical = args[0].asString();
              try (var resources = new BootResources(bootArtifact)) {
                return resources.read(logical).orElse(null);
              } catch (IllegalArgumentException invalid) {
                throw new KernelException(
                    ErrorCode.ACCESS_DENIED, "ACCESS_DENIED: " + invalid.getMessage(), invalid);
              } catch (IOException failure) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "Cannot read boot resource: " + logical, failure);
              }
            });
    members.put("initialCwd", (ProxyExecutable) args -> request.cwd().toString());
    members.put("initialEnv", (ProxyExecutable) args -> envProxy(request.environment()));
    members.put("bootClasspath", (ProxyExecutable) args -> classpathProxy(request.classpath()));
    members.put(
        "initArgs",
        (ProxyExecutable) args -> ProxyArray.fromList(new ArrayList<>(initArgs)));
    members.put("createTerminal", delegateMember(api, "createTerminal"));
    members.put(
        "runOneShotScript",
        (ProxyExecutable)
            args -> {
              if (args.length != 1)
                throw new IllegalArgumentException("CONFIG_ERROR: runOneShotScript expects 1 argument");
              int code = api.runOneShotScript(args[0]);
              exitCodeHolder[0] = code;
              return code;
            });
    members.put("awaitShutdown", delegateMember(api, "awaitShutdown"));
    return ProxyObject.fromMap(members);
  }

  private static ProxyObject scriptBridge(
      LaunchRequest request, Invocation invocation, JvkProcessApi api) {
    Map<String, Object> members = new LinkedHashMap<>();
    members.put(
        "startPipeline",
        (ProxyExecutable)
            args -> {
              if (args.length != 1)
                throw new IllegalArgumentException("CONFIG_ERROR: startPipeline expects 1 argument");
              return api.startPipeline(args[0]);
            });
    members.put("runtimeList", (ProxyExecutable) args -> api.scriptRuntimeList());
    members.put("processList", (ProxyExecutable) args -> api.scriptProcessList());
    members.put("initialCwd", (ProxyExecutable) args -> request.cwd().toString());
    members.put("initialEnv", (ProxyExecutable) args -> envProxy(request.environment()));
    members.put("bootClasspath", (ProxyExecutable) args -> classpathProxy(request.classpath()));
    members.put("runtimeId", (ProxyExecutable) args -> request.runtimeId());
    members.put("coreutilsPath", (ProxyExecutable) args -> resolveCoreutilsPath(request.classpath()));
    members.put(
        "scriptArgs",
        (ProxyExecutable) args -> ProxyArray.fromList(new ArrayList<>(invocation.arguments())));
    members.put(
        "scriptPath",
        (ProxyExecutable) args -> invocation.file() != null ? invocation.file().toString() : "");
    members.put(
        "defaultMaxCaptureBytes",
        (ProxyExecutable)
            args -> {
              String override = System.getProperty("truffleshell.test.maxCaptureBytes");
              if (override != null && !override.isBlank()) {
                try {
                  int val = Integer.parseInt(override.trim());
                  if (val >= 0 && val <= ManagedPipeline.MAX_CAPTURE_BYTES_LIMIT) return val;
                } catch (NumberFormatException ignored) {
                }
              }
              return ManagedPipeline.DEFAULT_MAX_CAPTURE_BYTES;
            });
    members.put("resolveDirectory", resolveDirectoryFn());
    members.put("resolvePath", resolvePathFn());
    members.put("resolveShebang", resolveShebangFn());
    return ProxyObject.fromMap(members);
  }

  private static ProxyObject shellBridge(LaunchRequest request, ProcessIo io, JvkProcessApi api) {
    Map<String, Object> members = new LinkedHashMap<>();
    for (String name :
        List.of(
            "spawn",
            "waitOutcome",
            "processList",
            "kill",
            "runtimeList",
            "terminalState",
            "tryCloseTerminal",
            "requestShutdown")) {
      members.put(name, delegateMember(api, name));
    }
    members.put(
        "startPipeline",
        (ProxyExecutable)
            args -> {
              if (args.length != 1)
                throw new IllegalArgumentException("CONFIG_ERROR: startPipeline expects 1 argument");
              return api.startPipeline(args[0]);
            });
    boolean[] afterCr = {false};
    members.put("readLine", (ProxyExecutable) args ->
        readLine(api, io, afterCr, args.length == 0 ? "" : args[0].asString()));
    members.put(
        "openEditor",
        (ProxyExecutable)
            args -> {
              if (args.length != 1 || !args[0].isString()) {
                throw new IllegalArgumentException("CONFIG_ERROR: openEditor expects 1 path string");
              }
              String target = args[0].asString();
              if (target.isEmpty()) {
                throw new IllegalArgumentException("CONFIG_ERROR: edit requires a file path");
              }
              if (!api.openEditor(target)) {
                throw new IllegalStateException("COMMAND_NOT_AVAILABLE: edit requires --web console");
              }
              return true;
            });
    members.put(
        "writeOut",
        (ProxyExecutable)
            args -> {
              if (args.length != 1)
                throw new IllegalArgumentException("writeOut expects 1 argument");
              try {
                io.out().write(args[0].asString().getBytes(StandardCharsets.UTF_8));
                io.out().flush();
              } catch (IOException failure) {
                throw new UncheckedIOException(failure);
              }
              return null;
            });
    members.put(
        "writeErr",
        (ProxyExecutable)
            args -> {
              if (args.length != 1)
                throw new IllegalArgumentException("writeErr expects 1 argument");
              try {
                io.err().write(args[0].asString().getBytes(StandardCharsets.UTF_8));
                io.err().flush();
              } catch (IOException failure) {
                throw new UncheckedIOException(failure);
              }
              return null;
            });
    members.put("initialCwd", (ProxyExecutable) args -> request.cwd().toString());
    members.put("initialEnv", (ProxyExecutable) args -> envProxy(request.environment()));
    members.put("bootClasspath", (ProxyExecutable) args -> classpathProxy(request.classpath()));
    members.put("runtimeId", (ProxyExecutable) args -> request.runtimeId());
    members.put("coreutilsPath", (ProxyExecutable) args -> resolveCoreutilsPath(request.classpath()));
    members.put("resolveDirectory", resolveDirectoryFn());
    members.put("resolvePath", resolvePathFn());
    members.put("resolveShebang", resolveShebangFn());
    return ProxyObject.fromMap(members);
  }

  private static ProxyExecutable resolveDirectoryFn() {
    return args -> {
      if (args.length != 2 || !args[0].isString() || !args[1].isString())
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "resolveDirectory expects cwd and target");
      try {
        Path resolved = Path.of(args[0].asString()).resolve(args[1].asString()).normalize();
        if (!Files.isDirectory(resolved))
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Not a directory: " + args[1].asString());
        return resolved.toRealPath().toString();
      } catch (InvalidPathException | IOException failure) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Invalid directory: " + args[1].asString(), failure);
      }
    };
  }

  private static ProxyExecutable resolvePathFn() {
    return args -> {
      if (args.length != 2 || !args[0].isString() || !args[1].isString())
        throw new KernelException(ErrorCode.CONFIG_ERROR, "resolvePath expects cwd and target");
      try {
        return Path.of(args[0].asString()).resolve(args[1].asString()).normalize().toString();
      } catch (InvalidPathException failure) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Invalid path: " + args[1].asString(), failure);
      }
    };
  }

  private static final Set<String> APPROVED_SHEBANG_INTERPRETERS =
      Set.of("tsh", "js", "python", "python3");

  /**
   * Controlled shebang parser (v0.2 §3.3, M2-SPEC §1.2.4): inspects only explicit path targets
   * ({@code ./}, {@code ../}, {@code /}), verifies {@code #!} at byte 0, strips trailing CR only
   * for matching, accepts only {@code /usr/bin/env <name>} or absolute path ending in {@code <name>}
   * with zero extra arguments, and never executes the Host interpreter.
   */
  private static ProxyExecutable resolveShebangFn() {
    return args -> {
      if (args.length != 2 || !args[0].isString() || !args[1].isString()) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "resolveShebang expects cwd and target");
      }
      String cwdStr = args[0].asString();
      String rawTarget = args[1].asString();
      if (!rawTarget.startsWith("./") && !rawTarget.startsWith("../") && !rawTarget.startsWith("/")) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE,
            "COMMAND_NOT_AVAILABLE: Shebang requires an explicit path: " + rawTarget);
      }
      Path target;
      try {
        target = Path.of(cwdStr).resolve(rawTarget).normalize();
      } catch (InvalidPathException invalid) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Invalid script path: " + rawTarget, invalid);
      }
      if (!Files.isRegularFile(target) || !Files.isReadable(target)) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Script not found or unreadable: " + rawTarget);
      }
      Path realPath;
      byte[] firstLineBytes;
      try {
        realPath = target.toRealPath();
        try (InputStream in = Files.newInputStream(realPath)) {
          int b0 = in.read();
          int b1 = in.read();
          if (b0 != '#' || b1 != '!') {
            throw new KernelException(
                ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported script interpreter in shebang");
          }
          ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
          int maxShebangBytes = 4096;
          boolean terminated = false;
          int ch;
          while ((ch = in.read()) >= 0) {
            if (ch == '\n') {
              terminated = true;
              break;
            }
            if (ch == 0) {
              throw new KernelException(
                  ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported script interpreter in shebang");
            }
            if (buf.size() >= maxShebangBytes) {
              throw new KernelException(
                  ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported script interpreter in shebang");
            }
            buf.write(ch);
          }
          if (!terminated && ch >= 0) {
            throw new KernelException(
                ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported script interpreter in shebang");
          }
          firstLineBytes = buf.toByteArray();
        }
      } catch (IOException failure) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Cannot read script: " + rawTarget, failure);
      }
      int matchEnd =
          (firstLineBytes.length > 0 && firstLineBytes[firstLineBytes.length - 1] == '\r')
              ? firstLineBytes.length - 1
              : firstLineBytes.length;
      String line = new String(firstLineBytes, 0, matchEnd, StandardCharsets.UTF_8).trim();
      if (line.isEmpty()) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported script interpreter in shebang");
      }
      String[] tokens = line.split("[ \t]+");
      String interpreter = null;
      if (tokens.length == 2 && "/usr/bin/env".equals(tokens[0])) {
        if (APPROVED_SHEBANG_INTERPRETERS.contains(tokens[1])) {
          interpreter = tokens[1];
        }
      } else if (tokens.length == 1 && tokens[0].startsWith("/")) {
        int slash = tokens[0].lastIndexOf('/');
        String base = tokens[0].substring(slash + 1);
        if (APPROVED_SHEBANG_INTERPRETERS.contains(base)) {
          interpreter = base;
        }
      }
      if (interpreter == null) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported script interpreter in shebang");
      }
      return ProxyObject.fromMap(Map.of("interpreter", interpreter, "path", realPath.toString()));
    };
  }

  private static String formatGuestError(Value errVal, JvkModuleFileSystem fs) {
    if (errVal == null) return "Script error";
    String msg = null;
    if (errVal.isException()) {
      try {
        errVal.throwException();
      } catch (org.graalvm.polyglot.PolyglotException pe) {
        return formatPolyglotError(pe, fs);
      } catch (RuntimeException other) {
        msg = other.toString();
      }
    }
    if (errVal.hasMembers() && errVal.hasMember("stack")) {
      Value stack = errVal.getMember("stack");
      if (stack != null && stack.isString()) {
        return fs != null ? fs.formatGuestText(stack.asString()) : stack.asString();
      }
    }
    String raw = msg != null ? msg : errVal.toString();
    return fs != null ? fs.formatGuestText(raw) : raw;
  }

  private static String formatPolyglotError(
      org.graalvm.polyglot.PolyglotException pe, JvkModuleFileSystem fs) {
    StringBuilder sb = new StringBuilder();
    String msg = pe.getMessage() != null ? pe.getMessage() : pe.toString();
    sb.append(fs != null ? fs.formatGuestText(msg) : msg);
    for (var frame : pe.getPolyglotStackTrace()) {
      if (frame.isGuestFrame()) {
        String loc = frame.toString();
        sb.append("\n    at ").append(fs != null ? fs.formatGuestText(loc) : loc);
      }
    }
    return sb.toString();
  }

  private static void writeGuestError(ProcessIo io, String text) {
    try {
      String line = text.endsWith("\n") ? text : text + "\n";
      io.err().write(line.getBytes(StandardCharsets.UTF_8));
      io.err().flush();
    } catch (IOException ignored) {
    }
  }

  private static ProxyExecutable delegateMember(JvkProcessApi api, String name) {
    return args -> {
      Object member = api.getMember(name);
      if (!(member instanceof ProxyExecutable exec))
        throw new KernelException(
            ErrorCode.ACCESS_DENIED, "ACCESS_DENIED: Capability not granted: " + name);
      return exec.execute(args);
    };
  }

  private static ProxyObject envProxy(Map<String, String> env) {
    Map<String, Object> copy = new LinkedHashMap<>();
    copy.putAll(env);
    return ProxyObject.fromMap(copy);
  }

  private static ProxyArray classpathProxy(List<Path> classpath) {
    List<Object> items = classpath.stream().map(p -> (Object) p.toString()).toList();
    return ProxyArray.fromList(items);
  }

  private static ProxyObject readLine(
      JvkProcessApi api, ProcessIo io, boolean[] afterCr, String prompt) {
    try {
      var edited = api.readEditedLine(prompt);
      if (edited != null) {
        return ProxyObject.fromMap(Map.of(
            "eof", edited.eof(), "interrupted", edited.interrupted(), "text", edited.text()));
      }
      if (!prompt.isEmpty()) {
        io.out().write(prompt.getBytes(StandardCharsets.UTF_8));
        io.out().flush();
      }
      InputStream in = io.in();
      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      int value;
      while (true) {
        value = in.read();
        if (afterCr[0] && value == '\n') {
          afterCr[0] = false;
          value = in.read();
        }
        afterCr[0] = value == '\r';
        if (value == -1 || value == '\n' || value == '\r') {
          break;
        }
        if (value == 3) {
          return ProxyObject.fromMap(Map.of("eof", false, "interrupted", true, "text", ""));
        }
        if (value == 8 || value == 127) {
          byte[] current = buffer.toByteArray();
          if (current.length > 0) {
            buffer.reset();
            buffer.write(current, 0, current.length - 1);
          }
        } else {
          buffer.write(value);
        }
      }
      if (value == -1 && buffer.size() == 0) {
        return ProxyObject.fromMap(Map.of("eof", true, "interrupted", false, "text", ""));
      }
      return ProxyObject.fromMap(
          Map.of(
              "eof",
              false,
              "interrupted",
              false,
              "text",
              buffer.toString(StandardCharsets.UTF_8)));
    } catch (IOException closed) {
      return ProxyObject.fromMap(Map.of("eof", true, "interrupted", false, "text", ""));
    }
  }

  private static String resolveCoreutilsPath(List<Path> bootClasspath) {
    if (bootClasspath == null || bootClasspath.isEmpty() || !WasmRuntime.isAvailable()) return null;
    try {
      Path jar = bootClasspath.get(0).toRealPath();
      Path dir = jar.getParent();
      if (dir == null) return null;
      Path wasm = dir.resolve("share/wasm/coreutils.wasm");
      if (Files.isRegularFile(wasm) && Files.isReadable(wasm)) {
        return wasm.toRealPath().toString();
      }
      return null;
    } catch (IOException unreadable) {
      return null;
    }
  }

  private static ProxyObject wasmParserBridge(Context context) {
    if (DENO_PARSER_WASM_SOURCE == null
        || !context.getEngine().getLanguages().containsKey(WasmRuntime.WASM)) {
      return ProxyObject.fromMap(Map.of("available", false));
    }
    Value module = context.eval(DENO_PARSER_WASM_SOURCE);
    Value instance = module.newInstance();
    Value exports = instance.getMember("exports");
    Value memory = exports.getMember("memory");
    Value alloc = exports.getMember("alloc");
    Value dealloc = exports.getMember("dealloc");
    Value parseFn = exports.getMember("parse");
    Value versionFn = exports.getMember("version");
    String version = readWasmPackedString(memory, dealloc, versionFn.execute().asLong());
    Map<String, Object> members = new LinkedHashMap<>();
    members.put("available", true);
    members.put("version", (ProxyExecutable) args -> version);
    members.put(
        "parseJson",
        (ProxyExecutable)
            args -> {
              if (args.length != 1 || !args[0].isString()) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "parseJson requires a single command string");
              }
              byte[] input = args[0].asString().getBytes(StandardCharsets.UTF_8);
              int ptr = input.length == 0 ? 0 : alloc.execute(input.length).asInt();
              try {
                long unsignedPtr = Integer.toUnsignedLong(ptr);
                for (int i = 0; i < input.length; i++) {
                  memory.writeBufferByte(unsignedPtr + i, input[i]);
                }
                long packed = parseFn.execute(ptr, input.length).asLong();
                return readWasmPackedString(memory, dealloc, packed);
              } finally {
                if (ptr != 0 && input.length > 0) {
                  dealloc.executeVoid(ptr, input.length);
                }
              }
            });
    return ProxyObject.fromMap(members);
  }

  private static String readWasmPackedString(Value memory, Value dealloc, long packed) {
    if (packed == 0L) return "";
    int ptr = (int) (packed >>> 32);
    int len = (int) (packed & 0xFFFFFFFFL);
    long unsignedPtr = Integer.toUnsignedLong(ptr);
    try {
      byte[] out = new byte[len];
      for (int i = 0; i < len; i++) {
        out[i] = memory.readBufferByte(unsignedPtr + i);
      }
      return new String(out, StandardCharsets.UTF_8);
    } finally {
      if (ptr != 0 && len > 0) {
        dealloc.executeVoid(ptr, len);
      }
    }
  }

  private static Source loadOptionalWasmSource(String resourcePath, String sourceName) {
    try (InputStream in =
        JavaScriptRuntime.class.getClassLoader().getResourceAsStream(resourcePath)) {
      if (in == null) return null;
      return Source.newBuilder("wasm", ByteSequence.create(in.readAllBytes()), sourceName)
          .mimeType("application/wasm")
          .cached(true)
          .build();
    } catch (IOException failure) {
      throw new UncheckedIOException(
          "Cannot read embedded TruffleShell WASM resource: " + resourcePath, failure);
    }
  }

  private static String loadResource(String path) {
    try (InputStream in = JavaScriptRuntime.class.getClassLoader().getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("Missing embedded TruffleShell resource: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new UncheckedIOException("Cannot read embedded TruffleShell resource: " + path, failure);
    }
  }
}
