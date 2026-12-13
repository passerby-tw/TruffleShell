package org.espressh.runtime;

import static org.espressh.runtime.ExecutionTiming.Phase.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.espressh.core.*;
import org.graalvm.polyglot.*;

/**
 * Language-neutral JVP execution provider coordinating {@link JvpRuntime} implementations
 * ({@link EspressoRuntime}, {@link JavaScriptRuntime}, {@link WasmRuntime}, and GraalPy) under
 * unified MAIN_BOUND lifecycle, IO redirection, interruption, and confirmed cleanup. No methods of
 * this class are exported to Guest code.
 */
public final class RuntimeProvider implements AutoCloseable {
  private static final boolean TRACE_WORKERS = Boolean.getBoolean("espressh.worker.trace");

  static final String PYTHON_ENTRY = ":python";
  static final String JAVASCRIPT_ENTRY = ":js";
  static final String WASM_ENTRY = WasmRuntime.ENTRY;
  static final String JAVASCRIPT_INIT_ENTRY = JavaScriptRuntime.INIT_ENTRY;
  static final String JAVASCRIPT_SHELL_ENTRY = JavaScriptRuntime.SHELL_ENTRY;

  private final EspressoRuntime espressoRuntime;
  private final JavaScriptRuntime javascriptRuntime = new JavaScriptRuntime();
  private final WasmRuntime wasmRuntime = new WasmRuntime();
  private Engine pythonEngine;

  private final ConcurrentHashMap<Long, Execution> executions = new ConcurrentHashMap<>();
  private boolean closed;
  private final java.util.function.Consumer<Execution> onStarted;

  public RuntimeProvider(Path bootstrapClasspath) {
    this(bootstrapClasspath, execution -> {});
  }

  RuntimeProvider(Path bootstrapClasspath, java.util.function.Consumer<Execution> onStarted) {
    this.onStarted = Objects.requireNonNull(onStarted);
    this.espressoRuntime = new EspressoRuntime(Objects.requireNonNull(bootstrapClasspath));
  }

  synchronized String engineVersion() {
    Engine javaEngine = espressoRuntime.engineIfInitialized();
    if (javaEngine != null) return javaEngine.getVersion();
    Engine jsEngine = javascriptRuntime.engineIfInitialized();
    if (jsEngine != null) return jsEngine.getVersion() + " (lazy)";
    Engine wasmEngine = wasmRuntime.engineIfInitialized();
    return wasmEngine != null ? wasmEngine.getVersion() + " (lazy)" : "lazy";
  }

  List<String> installedLanguages() {
    try (Engine probe =
        Engine.newBuilder()
            .useSystemProperties(false)
            .option("engine.WarnInterpreterOnly", "false")
            .build()) {
      var available = probe.getLanguages().keySet();
      List<String> supported = new ArrayList<>();
      for (String id : List.of("java", "js", "wasm", "python")) {
        if (available.contains(id)) supported.add(id);
      }
      return List.copyOf(supported);
    } catch (RuntimeException | LinkageError unavailable) {
      return List.of("java");
    }
  }

  List<Path> distributionClasspath(List<Path> application) {
    return espressoRuntime.distributionClasspath(application);
  }

  boolean sameDistribution(List<Path> parent, List<Path> child) {
    return espressoRuntime.sameDistribution(parent, child);
  }

  boolean sameBootClasspath(List<Path> parent, List<Path> child) {
    return espressoRuntime.sameBootClasspath(parent, child);
  }

  public String lifetimeMode() {
    return "MAIN_BOUND";
  }

  /** Receives a Host-bound sys projection; does not construct or define Guest public APIs. */
  public synchronized Execution start(
      ProcessRecord process, RuntimeProfile profile, ProcessIo io, Object sys) {
    return start(process, profile, io, sys, false, null);
  }

  /** Temporary dedicated JBox worker; caller owns its lifetime. Not a Guest API. */
  public synchronized Execution startAppletWorker(
      ProcessRecord process, RuntimeProfile profile, ProcessIo io, Object sys) {
    return start(process, profile, io, sys, true, null);
  }

  sealed interface ScriptLaunch permits PythonLaunch, RuntimeLaunch {
    java.util.function.LongConsumer attachForeground();
  }

  record RuntimeLaunch(JvpRuntime.Launch launch) implements ScriptLaunch {
    @Override
    public java.util.function.LongConsumer attachForeground() {
      return launch.attachForeground();
    }
  }

  synchronized RuntimeLaunch prepareJavaScript(
      LaunchRequest request, java.util.function.LongConsumer attachForeground) {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Provider is closed");
    var invocation = JavaScriptRuntime.parse(request);
    return new RuntimeLaunch(javascriptRuntime.prepare(invocation, attachForeground));
  }

  synchronized RuntimeLaunch prepareJavaScriptSystem(
      JavaScriptRuntime.Role role, LaunchRequest request, Path bootArtifact) {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Provider is closed");
    var invocation = JavaScriptRuntime.systemInvocation(role, request, bootArtifact);
    return new RuntimeLaunch(javascriptRuntime.prepare(invocation, null));
  }

  synchronized RuntimeLaunch prepareTboxApplet(
      LaunchRequest request, Path bootArtifact, java.util.function.LongConsumer attachForeground) {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Provider is closed");
    var invocation = JavaScriptRuntime.tboxAppletInvocation(request, bootArtifact);
    return new RuntimeLaunch(javascriptRuntime.prepare(invocation, attachForeground));
  }

  synchronized RuntimeLaunch prepareWasm(
      LaunchRequest request, java.util.function.LongConsumer attachForeground) {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Provider is closed");
    var invocation = WasmRuntime.parse(request);
    return new RuntimeLaunch(wasmRuntime.prepare(invocation, attachForeground));
  }

  record PythonLaunch(
      Engine engine,
      PythonRuntime.Invocation invocation,
      java.util.function.LongConsumer attachForeground,
      java.util.function.LongConsumer interruptInput,
      java.util.function.LongConsumer clearInterrupt)
      implements ScriptLaunch {}

  synchronized PythonLaunch preparePython(
      LaunchRequest request,
      java.util.function.LongConsumer attachForeground,
      java.util.function.LongConsumer interruptInput,
      java.util.function.LongConsumer clearInterrupt) {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Provider is closed");
    if (!"Linux".equals(System.getProperty("os.name"))
        || !"amd64".equals(System.getProperty("os.arch"))
        || !"GraalVM Community".equals(System.getProperty("java.vendor"))
        || !"25.0.5.0.3".equals(System.getProperty("java.version")))
      throw new KernelException(
          ErrorCode.COMMAND_NOT_AVAILABLE,
          "Python requires Linux x86_64 and GraalVM Community JDK 25.0.5.0.3");
    var invocation = PythonRuntime.parse(request);
    if (pythonEngine == null) {
      try {
        pythonEngine = PythonRuntime.newEngine();
      } catch (KernelException unavailable) {
        throw unavailable;
      } catch (RuntimeException | LinkageError unavailable) {
        throw new KernelException(
            ErrorCode.START_FAILED, "Cannot load the Python runtime", unavailable);
      }
    }
    return new PythonLaunch(
        pythonEngine, invocation, attachForeground, interruptInput, clearInterrupt);
  }

  synchronized Execution start(
      ProcessRecord process,
      RuntimeProfile profile,
      ProcessIo io,
      Object sys,
      ScriptLaunch script) {
    return start(process, profile, io, sys, false, script);
  }

  private Execution start(
      ProcessRecord process,
      RuntimeProfile profile,
      ProcessIo io,
      Object sys,
      boolean appletWorker,
      ScriptLaunch script) {
    Objects.requireNonNull(process);
    Objects.requireNonNull(io);
    Objects.requireNonNull(sys);
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Provider is closed");
    if (script == null) {
      Objects.requireNonNull(profile);
      if (!profile.id().equals(process.request().runtimeId()))
        throw new KernelException(ErrorCode.RUNTIME_NOT_FOUND, "Runtime profile mismatch");
      if (!profile.provider().equals("espresso") || !profile.contextOptions().isEmpty())
        throw new KernelException(
            ErrorCode.CONFIG_ERROR,
            "Only the fixed Espresso policy with no extra context options is supported");
    }
    if (executions.containsKey(process.pid()))
      throw new KernelException(ErrorCode.INVALID_STATE, "PID already has an execution");
    process.starting();
    Execution execution = new Execution(process, profile, io, sys, appletWorker, script);
    executions.put(process.pid(), execution);
    try {
      if (script != null) {
        onStarted.accept(execution);
        if (script.attachForeground() != null) script.attachForeground().accept(process.pid());
      }
      execution.worker.start();
    } catch (RuntimeException | Error failure) {
      executions.remove(process.pid(), execution);
      process.confirm(
          ProcessOutcome.failed(ErrorCode.START_FAILED, "Host execution worker did not start"));
      try {
        io.close();
      } catch (Exception closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      execution.cleanup.complete(null);
      throw failure;
    }
    if (script == null) onStarted.accept(execution);
    return execution;
  }

  public final class Execution {
    private final ExecutionTiming timing = ExecutionTiming.create();
    private final ProcessRecord process;
    private final RuntimeProfile profile;
    private ProcessIo io;
    private final Object sys;
    private final org.espressh.runtime.graphics.HostGraphicsService graphics;
    private final Thread worker;
    private final CompletableFuture<Void> cleanup = new CompletableFuture<>();
    private final boolean appletWorker;
    private final ScriptLaunch script;
    private PythonRuntime.Session pythonSession;
    private boolean pythonInterruptPending;
    private final LinkedBlockingQueue<AppletCommand> commands = new LinkedBlockingQueue<>();
    private volatile AppletCommand activeCommand;
    private volatile Value cooperativeDispatcher;
    private long appletGeneration;
    private final org.espressh.runtime.substitutions.EnvSubstitution.EnvironmentState environment;
    private boolean accepting = true;
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private Context context;
    private boolean stop;
    private boolean contextClosing;
    private volatile boolean cancellationClosed;
    private final CompletableFuture<Void> contextClosed = new CompletableFuture<>();
    private volatile Throwable diagnosticCause;

    private Execution(
        ProcessRecord process,
        RuntimeProfile profile,
        ProcessIo io,
        Object sys,
        boolean appletWorker,
        ScriptLaunch script) {
      this.process = process;
      this.profile = profile;
      this.io = io;
      this.sys = sys;
      this.graphics = new org.espressh.runtime.graphics.HostGraphicsService(process.pid());
      this.appletWorker = appletWorker;
      this.script = script;
      environment =
          new org.espressh.runtime.substitutions.EnvSubstitution.EnvironmentState(
              process.request().environment());
      worker = new Thread(this::run, "jvp-" + process.pid());
    }

    public ProcessRecord process() {
      return process;
    }

    /** Host verification/diagnostics only; never exported as a Guest capability. */
    public int graphicsResourceCount() {
      return graphics.resourceCount();
    }

    long terminalId() {
      return sys instanceof JvkProcessApi api ? api.terminalId() : -1;
    }

    boolean shellCaller() {
      return sys instanceof JvkProcessApi api && api.shellCaller();
    }

    public CompletableFuture<Void> readyCompletion() {
      return ready.copy();
    }

    /** Existing dispatchers retain their original execution directory. */
    public CompletableFuture<Integer> invokeApplet(List<String> arguments) {
      return invokeApplet(arguments, process.request().cwd());
    }

    /** Command CWD is copied as invocation data; Context CWD remains fixed. */
    public CompletableFuture<Integer> invokeApplet(List<String> arguments, Path cwd) {
      return invokeApplet(arguments, cwd, process.request().environment());
    }

    public synchronized CompletableFuture<Integer> invokeApplet(
        List<String> arguments, Path cwd, Map<String, String> env) {
      return invokeApplet(arguments, cwd, env, () -> {}, () -> {});
    }

    synchronized CompletableFuture<Integer> invokeApplet(
        List<String> arguments,
        Path cwd,
        Map<String, String> env,
        Runnable beforeEntry,
        Runnable afterEntry) {
      if (!appletWorker) throw new KernelException(ErrorCode.INVALID_STATE, "Not an applet worker");
      if (!accepting || stop || process.state().terminal())
        throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Applet worker is stopped");
      List<String> snapshot = List.copyOf(arguments);
      if (snapshot.isEmpty() || List.of("init", "esh", "tsh", "shutdown").contains(snapshot.get(0)))
        throw new KernelException(ErrorCode.COMMAND_NOT_AVAILABLE, "Not a worker applet target");
      var command =
          new AppletCommand(
              Math.incrementExact(appletGeneration),
              snapshot,
              cwd.toAbsolutePath().normalize().toString(),
              Map.copyOf(env),
              Objects.requireNonNull(beforeEntry),
              Objects.requireNonNull(afterEntry),
              new CompletableFuture<>());
      appletGeneration = command.generation();
      commands.add(command);
      return command.result().copy();
    }

    private record AppletCommand(
        long generation,
        List<String> arguments,
        String cwd,
        Map<String, String> environment,
        Runnable beforeEntry,
        Runnable afterEntry,
        CompletableFuture<Integer> result) {}

    /** Capture invocation identity before control dispatch so a late event cannot hit its successor. */
    Runnable appletInterrupt(Runnable unblockInput) {
      Value dispatcher = cooperativeDispatcher;
      if (!appletWorker || dispatcher == null) return null;
      AppletCommand command = activeCommand;
      if (command == null) return () -> {};
      return () -> {
        synchronized (command) {
          if (activeCommand != command
              || command.result().isDone()
              || process.state() != ProcessState.RUNNING) return;
          if (dispatcher.invokeMember("interruptApplet", command.generation()).asBoolean()) {
            unblockInput.run();
          }
        }
      };
    }

    Runnable runtimeInterrupt() {
      if (script instanceof RuntimeLaunch runtimeLaunch) {
        return runtimeLaunch.launch().interruptHook();
      }
      return pythonInterrupt();
    }

    Runnable pythonInterrupt() {
      if (!(script instanceof PythonLaunch)) return null;
      return () -> {
        PythonRuntime.Session session;
        synchronized (this) {
          if (stop || contextClosing || cleanup.isDone()) return;
          session = pythonSession;
          if (session == null) {
            pythonInterruptPending = true;
            return;
          }
        }
        session.interrupt();
      };
    }

    private synchronized void rejectCommands(Throwable cause) {
      accepting = false;
      if (activeCommand != null) activeCommand.result().completeExceptionally(cause);
      AppletCommand command;
      while ((command = commands.poll()) != null) command.result().completeExceptionally(cause);
      ready.completeExceptionally(cause);
    }

    private void runApplets(Context guest, Value dispatcher) throws InterruptedException {
      while (true) {
        synchronized (this) {
          if (stop) throw new StoppedBeforeEntry();
        }
        AppletCommand command = commands.poll(100, TimeUnit.MILLISECONDS);
        if (command == null) continue;
        synchronized (this) {
          activeCommand = command;
          if (stop) throw new StoppedBeforeEntry();
        }
        Integer code = null;
        Throwable commandFailure = null;
        boolean fatal = false, prepared = false;
        try {
          environment.replace(command.environment());
          boolean cwdEntry = dispatcher.canInvokeMember("runAppletAt");
          if (!cwdEntry
              && !command
                  .cwd()
                  .equals(process.request().cwd().toAbsolutePath().normalize().toString())) {
            throw new KernelException(
                ErrorCode.COMMAND_NOT_AVAILABLE,
                "COMMAND_NOT_AVAILABLE: dispatcher does not support per-command CWD");
          }
          var arguments = new ArrayList<>(command.arguments());
          if (cwdEntry) arguments.add(0, command.cwd());
          Value array =
              guest
                  .getBindings("java")
                  .getMember("[Ljava.lang.String;")
                  .newInstance(arguments.size());
          for (int i = 0; i < arguments.size(); i++) array.setArrayElement(i, arguments.get(i));
          if (cooperativeDispatcher != null) {
            dispatcher.invokeMember("beginApplet", command.generation());
            prepared = true;
          }
          command.beforeEntry().run();
          code = dispatcher.invokeMember(cwdEntry ? "runAppletAt" : "runApplet", array).asInt();
        } catch (PolyglotException failure) {
          commandFailure = failure;
          fatal =
              failure.isExit()
                  || failure.isCancelled()
                  || failure.isInternalError()
                  || failure.isHostException();
        } catch (RuntimeException | Error failure) {
          // Espresso may unwind exit/cancel using an internal Error rather than PolyglotException.
          commandFailure = failure;
          fatal =
              !(failure instanceof KernelException k
                  && k.code() == ErrorCode.COMMAND_NOT_AVAILABLE);
        } finally {
          synchronized (command) {
            try {
              if (prepared && !fatal) dispatcher.invokeMember("endApplet", command.generation());
            } catch (RuntimeException | Error cleanupFailure) {
              if (commandFailure == null) commandFailure = cleanupFailure;
              else commandFailure.addSuppressed(cleanupFailure);
              fatal = true;
            } finally {
              try {
                command.afterEntry().run();
                environment.replace(process.request().environment());
              } catch (RuntimeException | Error cleanupFailure) {
                if (commandFailure == null) commandFailure = cleanupFailure;
                else commandFailure.addSuppressed(cleanupFailure);
                fatal = true;
              } finally {
                activeCommand = null;
              }
            }
          }
        }
        if (commandFailure == null) command.result().complete(code);
        else command.result().completeExceptionally(commandFailure);
        if (fatal) {
          if (commandFailure instanceof Error error) throw error;
          throw (RuntimeException) commandFailure;
        }
      }
    }

    public Throwable diagnosticCause() {
      return diagnosticCause;
    }

    public CompletableFuture<Void> cleanupCompletion() {
      return cleanup.copy();
    }

    /** Runs on a Host control worker, never a UI event thread. May block in runtime cancellation. */
    public void stop() {
      stopWithIoUnblock(() -> {});
    }

    /**
     * Core supplies owned-IO unblock before runtime cancellation; never run under an execution
     * lock.
     */
    public void stopWithIoUnblock(Runnable unblockIo) {
      Objects.requireNonNull(unblockIo);
      Context active;
      boolean firstStop;
      synchronized (this) {
        if (cleanup.isDone()) return;
        firstStop = !stop;
        process.requestStop();
        stop = true;
        accepting = false;
        active = contextClosing ? null : context;
        if (active != null) contextClosing = true;
      }
      if (firstStop) traceWorker("STOP_REQUEST", true);
      try {
        unblockIo.run();
        if (script instanceof RuntimeLaunch runtimeLaunch) runtimeLaunch.launch().abort();
        if (sys instanceof JvkProcessApi api) api.unblockProcessIo();
        io.unblockBorrowedWriters();
        graphics.beginClose();
        if (sys instanceof JvkProcessApi api) api.close();
      } finally {
        try {
          if (active != null) closeContext(active, true);
        } finally {
          graphics.close();
        }
      }
    }

    private void closeContext(Context guest, boolean cancel) {
      traceWorker("CONTEXT_CLOSE cancel=" + cancel, false);
      try {
        guest.close(cancel);
        synchronized (this) {
          cancellationClosed = cancel && stop;
        }
        contextClosed.complete(null);
      } catch (RuntimeException | Error failure) {
        contextClosed.completeExceptionally(failure);
        throw failure;
      }
    }

    private void finishContext(Context guest, boolean cancelOnClose) {
      boolean own, cancel;
      synchronized (this) {
        own = !contextClosing;
        cancel = stop || cancelOnClose;
        if (own) contextClosing = true;
      }
      if (own) closeContext(guest, cancel);
      else {
        try {
          contextClosed.join();
        } catch (CompletionException failure) {
          if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
          if (failure.getCause() instanceof Error error) throw error;
          throw failure;
        }
      }
    }

    private void traceWorker(String event, boolean includeCaller) {
      if (!TRACE_WORKERS || !appletWorker) return;
      System.err.println(
          "WORKER_TRACE: "
              + event
              + " owner="
              + process.parentPid()
              + " worker="
              + process.pid()
              + " vt="
              + terminalId()
              + " state="
              + process.state()
              + " thread="
              + Thread.currentThread().getName());
      if (includeCaller) new Exception("Worker stop request origin").printStackTrace(System.err);
    }

    private void run() {
      ProcessOutcome result = null;
      Context created = null;
      boolean[] initializingJava = {false};
      boolean entryStarted = false;
      org.espressh.runtime.substitutions.EnvSubstitution.begin(environment);
      try {
        LaunchRequest request = process.request();
        synchronized (this) {
          if (stop) throw new StoppedBeforeEntry();
        }
        // File opens run on this execution thread, outside Kernel/ProcessTable locks.
        // The original borrowed streams remain available if a partial open fails.
        timing.begin(IO_SETUP);
        try {
          io = io.redirectOutputs(request);
          if (sys instanceof JvkProcessApi api) api.bindProcessIo(io, environment::snapshot);
        } catch (java.io.IOException | SecurityException failure) {
          throw new KernelException(
              ErrorCode.START_FAILED,
              "Cannot open redirected output: " + failure.getMessage(),
              failure);
        }
        if (script instanceof RuntimeLaunch runtimeLaunch) {
          timing.begin(CONTEXT_BUILD);
          created = runtimeLaunch.launch().create(process, io, sys);
          synchronized (this) {
            context = created;
            if (stop) throw new StoppedBeforeEntry();
            process.running();
            entryStarted = true;
            ready.complete(null);
          }
          timing.begin(MAIN);
          int exitCode = runtimeLaunch.launch().run(created, process, io, sys);
          result = ProcessOutcome.exited(exitCode);
          return;
        }
        if (script instanceof PythonLaunch python) {
          timing.begin(CONTEXT_BUILD);
          created = PythonRuntime.create(python.engine(), python.invocation(), request, io);
          synchronized (this) {
            context = created;
            if (stop) throw new StoppedBeforeEntry();
          }
          timing.begin(HOST_BINDINGS);
          var session =
              new PythonRuntime.Session(
                  created,
                  python.invocation(),
                  io,
                  sys,
                  () -> python.interruptInput().accept(process.pid()),
                  () -> python.clearInterrupt().accept(process.pid()));
          boolean pending;
          synchronized (this) {
            if (stop) throw new StoppedBeforeEntry();
            pythonSession = session;
            pending = pythonInterruptPending;
            process.running();
            entryStarted = true;
            ready.complete(null);
          }
          if (pending) session.interrupt();
          timing.begin(MAIN);
          result = ProcessOutcome.exited(session.run());
          return;
        }
        timing.begin(ENTRY_RESOLVE);
        EspressoRuntime.Entry entry = espressoRuntime.resolve(request);
        created = espressoRuntime.buildContext(request, entry, profile, io, sys, timing);
        synchronized (this) {
          context = created;
          if (stop) throw new StoppedBeforeEntry();
        }
        EspressoRuntime.PreparedEntry prepared =
            espressoRuntime.initializeAndResolveEntry(
                created,
                entry,
                sys,
                graphics,
                io,
                appletWorker,
                timing,
                flag -> initializingJava[0] = flag);
        if (prepared.cooperativeDispatcher() != null) {
          cooperativeDispatcher = prepared.cooperativeDispatcher();
        }
        timing.begin(ENTRY_READY);
        synchronized (this) {
          if (stop) throw new StoppedBeforeEntry();
          process.running();
          entryStarted = true;
          ready.complete(null);
        }
        timing.begin(MAIN);
        if (appletWorker) runApplets(created, prepared.guestClass());
        else prepared.guestClass().invokeMember("main", prepared.guestArray());
        result = ProcessOutcome.exited(0);
      } catch (StoppedBeforeEntry e) {
        result = ProcessOutcome.cancelled(false);
      } catch (PolyglotException e) {
        diagnosticCause = e;
        if (e.isCancelled()) result = ProcessOutcome.cancelled(false);
        else if (e.isExit()) result = ProcessOutcome.exited(e.getExitStatus());
        else
          result =
              ProcessOutcome.failed(
                  entryStarted ? ErrorCode.START_FAILED : ErrorCode.ENTRY_NOT_FOUND,
                  entryStarted ? "Guest execution failed" : "Guest initialization or entry failed");
      } catch (Throwable e) {
        diagnosticCause = e;
        result =
            ProcessOutcome.failed(
                e instanceof KernelException k ? k.code() : ErrorCode.START_FAILED,
                e instanceof KernelException k ? k.getMessage() : "Runtime execution failed");
      } finally {
        timing.begin(ENTRY_END);
        // Both a returned main and a failed Java boot can leave Guest threads running.
        // Cancellation for cleanup alone preserves the original process outcome.
        boolean cancelOnClose =
            script != null
                || diagnosticCause == null
                || (initializingJava[0]
                    && result != null
                    && result.state() == ProcessState.FAILED);
        traceWorker("ENTRY_ENDED", false);
        org.espressh.runtime.substitutions.EnvSubstitution.end();
        rejectCommands(new KernelException(ErrorCode.RESOURCE_CLOSED, "Execution ended"));
        // Application mode is MAIN_BOUND; worker remains live between commands.
        Throwable terminationFailure = null;
        try {
          timing.begin(GRAPHICS_BEGIN_CLOSE);
          graphics.beginClose();
          try {
            // MAIN_BOUND must release Host-blocked Guest IO before Context cancellation.
            // Stop owned children while inherited streams remain open, then close only
            // our endpoint ends. A pipe writer close preserves pending output for its parent.
            try {
              timing.begin(CHILDREN_CLOSE);
              if (sys instanceof JvkProcessApi api) api.close();
            } finally {
              timing.begin(IO_CLOSE);
              try {
                io.close();
              } catch (Throwable ioFailure) {
                diagnosticCause = ioFailure;
                result = ProcessOutcome.failed(ErrorCode.START_FAILED, "IO cleanup failed");
              }
            }
          } finally {
            try {
              timing.begin(CONTEXT_CLOSE);
              if (created != null) finishContext(created, cancelOnClose);
            } finally {
              timing.begin(GRAPHICS_CLOSE);
              graphics.close();
            }
          }
        } catch (PolyglotException e) {
          if (e.isExit()) {
            result = ProcessOutcome.exited(e.getExitStatus());
            diagnosticCause = null;
          } else if (e.isCancelled()) result = ProcessOutcome.cancelled(false);
          else {
            diagnosticCause = e;
            terminationFailure = e;
          }
        } catch (Throwable e) {
          diagnosticCause = e;
          terminationFailure = e;
        }
        timing.begin(CONFIRM);
        if (terminationFailure == null && cancellationClosed)
          result = ProcessOutcome.cancelled(false);
        if (terminationFailure != null) {
          // A failed close is not proof of termination. Retain the Context and PID.
          System.err.println("CONTEXT_CLEANUP_FAILED: PID " + process.pid());
          terminationFailure.printStackTrace(System.err);
          process.requestStop();
          try {
            timing.emit(process, appletWorker, false);
          } finally {
            cleanup.completeExceptionally(terminationFailure);
          }
        } else {
          synchronized (this) {
            context = null;
            cooperativeDispatcher = null;
            pythonSession = null;
          }
          if (result == null)
            result = ProcessOutcome.failed(ErrorCode.START_FAILED, "No runtime result");
          boolean confirmed = process.confirm(result);
          // Report ordinary application failures only after final cleanup mapping.
          // Worker failures already have their owner-aware coordinator diagnostic.
          Throwable original = diagnosticCause;
          if (confirmed
              && !appletWorker
              && result.state() == ProcessState.FAILED
              && original != null) {
            System.err.println("MANAGED_EXECUTION_FAILED: PID " + process.pid());
            original.printStackTrace(System.err);
          }
          traceWorker(
              "CLEANUP_CONFIRMED exit=" + result.exitCode() + " error=" + result.error(), false);
          executions.remove(process.pid(), this);
          try {
            timing.emit(process, appletWorker, true);
          } finally {
            cleanup.complete(null);
          }
        }
      }
    }
  }

  private static final class StoppedBeforeEntry extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  @Override
  public void close() {
    List<Execution> active;
    synchronized (this) {
      closed = true;
      active = List.copyOf(executions.values());
    }
    for (Execution execution : active) execution.stop();
    for (Execution execution : active) execution.cleanupCompletion().join();
    try {
      try {
        try {
          javascriptRuntime.close();
        } finally {
          wasmRuntime.close();
        }
      } finally {
        if (pythonEngine != null) pythonEngine.close();
      }
    } finally {
      espressoRuntime.close();
    }
  }
}
