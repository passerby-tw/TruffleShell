package org.espressh.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import org.espressh.core.BootResources;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

final class JavaScriptRuntime implements JvpRuntime {
  static final String JS = "js";
  static final String INIT_ENTRY = "js:init";
  static final String SHELL_ENTRY = "js:esh";
  static final String INIT_RESOURCE = "META-INF/espressh/init.js";
  static final String SHELL_RESOURCE = "META-INF/espressh/esh.js";
  private static final String JVK_INIT_MODULE = "META-INF/espressh/modules/jvk-init.mjs";
  private static final String JVK_SHELL_MODULE = "META-INF/espressh/modules/jvk-shell.mjs";
  private static final String NODE_PATH_MODULE = "META-INF/espressh/modules/node-path.mjs";
  private static final String BOOTSTRAP_KEY = "__jvk_bootstrap_once";

  private static final Source PREIMPORT_INIT =
      Source.newBuilder(JS, "import 'jvk:init';", "jvk-bootstrap-init.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();
  private static final Source PREIMPORT_SHELL =
      Source.newBuilder(JS, "import 'jvk:shell';", "jvk-bootstrap-shell.mjs")
          .mimeType("application/javascript+module")
          .internal(true)
          .buildLiteral();

  private static final String JVK_INIT_SOURCE = loadResource(JVK_INIT_MODULE);
  private static final String JVK_SHELL_SOURCE = loadResource(JVK_SHELL_MODULE);
  private static final String NODE_PATH_SOURCE = loadResource(NODE_PATH_MODULE);
  private static final Source INIT_SOURCE =
      Source.newBuilder(JS, loadResource(INIT_RESOURCE), "jar:espressh/init.js")
          .mimeType("application/javascript+module")
          .buildLiteral();
  private static final Source SHELL_SOURCE =
      Source.newBuilder(JS, loadResource(SHELL_RESOURCE), "jar:espressh/esh.js")
          .mimeType("application/javascript+module")
          .buildLiteral();

  private static final JvkModuleFileSystem INIT_FS =
      new JvkModuleFileSystem(Map.of("jvk:init", JVK_INIT_SOURCE, "node:path", NODE_PATH_SOURCE));
  private static final JvkModuleFileSystem SHELL_FS =
      new JvkModuleFileSystem(Map.of("jvk:shell", JVK_SHELL_SOURCE, "node:path", NODE_PATH_SOURCE));

  enum Role {
    SCRIPT,
    INIT,
    SHELL
  }

  record Invocation(Role role, String code, Path file, List<String> arguments, Path bootArtifact) {}

  private Engine engine;
  private boolean closed;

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
          Role.SCRIPT, words.get(2), null, List.copyOf(words.subList(3, words.size())), null);
    }
    if (words.size() >= 2 && !words.get(1).startsWith("-") && words.get(1).endsWith(".js")) {
      try {
        return new Invocation(
            Role.SCRIPT,
            null,
            request.cwd().resolve(words.get(1)),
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
    if (role == Role.INIT && request.argv().size() != 1)
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Unsupported init arguments");
    if (role == Role.SHELL && request.argv().size() != 1)
      throw new KernelException(ErrorCode.CONFIG_ERROR, "esh does not accept arguments");
    return new Invocation(role, null, null, List.of(), Objects.requireNonNull(bootArtifact));
  }

  Launch prepare(Invocation invocation, LongConsumer attachForeground) {
    return new Launch(engine(), invocation, attachForeground);
  }

  static Engine newEngine() {
    var created = Engine.newBuilder().useSystemProperties(false).build();
    if (created.getLanguages().containsKey(JS)) return created;
    created.close();
    throw new KernelException(
        ErrorCode.COMMAND_NOT_AVAILABLE, "JavaScript runtime is not installed");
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
      var builder =
          Context.newBuilder(JS)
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
        case INIT -> builder.allowIO(IOAccess.newBuilder().fileSystem(INIT_FS).build());
        case SHELL -> builder.allowIO(IOAccess.newBuilder().fileSystem(SHELL_FS).build());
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
            throw new KernelException(ErrorCode.ACCESS_DENIED, "Init bridge requires JvkProcessApi");
          bootstrapModule(context, PREIMPORT_INIT, initBridge(process.request(), api, invocation.bootArtifact()));
          context.eval(INIT_SOURCE);
          yield 0;
        }
        case SHELL -> {
          if (!(sys instanceof JvkProcessApi api) || !api.shellCaller())
            throw new KernelException(ErrorCode.ACCESS_DENIED, "Shell bridge requires shell JvkProcessApi");
          bootstrapModule(context, PREIMPORT_SHELL, shellBridge(process.request(), io, api));
          context.eval(SHELL_SOURCE);
          yield 0;
        }
      };
    }
  }

  private static void bootstrapModule(Context context, Source preimport, ProxyObject bridge) {
    AtomicBoolean consumed = new AtomicBoolean(false);
    Value bindings = context.getBindings(JS);
    bindings.putMember(
        BOOTSTRAP_KEY,
        (ProxyExecutable)
            args -> {
              if (!consumed.compareAndSet(false, true))
                throw new SecurityException("Bootstrap capability already consumed");
              return bridge;
            });
    try {
      context.eval(preimport);
    } finally {
      bindings.removeMember(BOOTSTRAP_KEY);
    }
  }

  private static ProxyObject initBridge(
      LaunchRequest request, JvkProcessApi api, Path bootArtifact) {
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
    members.put("createTerminal", delegateMember(api, "createTerminal"));
    members.put("awaitShutdown", delegateMember(api, "awaitShutdown"));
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
    members.put("readLine", (ProxyExecutable) args -> readLine(io.in()));
    members.put(
        "writeOut",
        (ProxyExecutable)
            args -> {
              if (args.length != 1) throw new IllegalArgumentException("writeOut expects 1 argument");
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
              if (args.length != 1) throw new IllegalArgumentException("writeErr expects 1 argument");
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
    members.put(
        "resolveDirectory",
        (ProxyExecutable)
            args -> {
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
            });
    members.put(
        "resolvePath",
        (ProxyExecutable)
            args -> {
              if (args.length != 2 || !args[0].isString() || !args[1].isString())
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "resolvePath expects cwd and target");
              try {
                return Path.of(args[0].asString()).resolve(args[1].asString()).normalize().toString();
              } catch (InvalidPathException failure) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "Invalid path: " + args[1].asString(), failure);
              }
            });
    return ProxyObject.fromMap(members);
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

  private static ProxyObject readLine(InputStream in) {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    try {
      int value;
      while ((value = in.read()) != -1 && value != '\n' && value != '\r') {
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

  private static String loadResource(String path) {
    try (InputStream in = JavaScriptRuntime.class.getClassLoader().getResourceAsStream(path)) {
      if (in == null) throw new IllegalStateException("Missing embedded JS resource: " + path);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new UncheckedIOException("Cannot load embedded JS resource: " + path, failure);
    }
  }
}
