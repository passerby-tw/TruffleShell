package org.espressh.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.espressh.core.*;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.ProcessHandler;
import org.graalvm.polyglot.proxy.*;

/** Caller-bound projection of JVK's public process interface. Never exports Kernel objects. */
public final class JvkProcessApi implements ProxyObject, AutoCloseable {
  private final ProcessTable table;
  private final RuntimeProvider provider;
  private final Function<String, RuntimeProfile> profiles;
  private final VirtualTerminalService vts;
  private final long caller, terminal;
  private final boolean allowed;
  private final Map<Long, CompletableFuture<Void>> children = new ConcurrentHashMap<>();
  private TerminalAppletWorker worker;
  private LaunchRequest workerSnapshot;
  private String dispatcher;
  private volatile boolean closed;
  private final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
  private final CompletableFuture<Void> ownedCleanup = new CompletableFuture<>();
  private Thread closingThread;
  private JVK processKernel;
  private volatile ProcessIo effectiveIo;
  private volatile Supplier<Map<String,String>> environmentSnapshot;
  private Runnable processIoAbort = () -> {};
  private final Set<ManagedProcessEndpoint> processEndpoints = ConcurrentHashMap.newKeySet();
  private final Set<ManagedPythonProcess> pythonProcesses = ConcurrentHashMap.newKeySet();
  private final Set<ManagedPipeline> activePipelines = ConcurrentHashMap.newKeySet();
  private final Set<Runnable> activePipelineStopHooks = ConcurrentHashMap.newKeySet();
  private final Set<CompletableFuture<Void>> inFlightPipelineStarts = ConcurrentHashMap.newKeySet();
  private volatile org.espressh.runtime.nodelibs.NodeHostLoop scriptLoop;

  long terminalId() {
    return terminal;
  }

  VirtualTerminalService.EditedLine readEditedLine(String prompt) throws IOException {
    if (!shellCaller || terminal <= 0) return null;
    return vts.readEditedLine(terminal, caller, prompt);
  }

  boolean openEditor(String path) {
    if (!shellCaller || terminal <= 0 || processKernel == null) return false;
    return processKernel.openEditor(terminal, path);
  }

  private JVK terminalKernel;
  private final Set<GuestTerminalEndpoint> frontends = ConcurrentHashMap.newKeySet();

  JvkProcessApi forTerminals(JVK owner) { terminalKernel = owner; processKernel = owner; return this; }

  JvkProcessApi forManagedProcesses(JVK owner) { processKernel = owner; return this; }

  void bindProcessIo(ProcessIo io, Supplier<Map<String,String>> environment) {
    effectiveIo = io;
    environmentSnapshot = environment;
  }

  void unblockProcessIo() { processIoAbort.run(); }

  boolean isClosing() { return closed || closeFuture.isDone(); }

  void pipelineFinished(ManagedPipeline pipeline) { activePipelines.remove(pipeline); }

  CompletableFuture<Void> ownerClosedFuture() { return closeFuture.copy(); }

  synchronized void processAuthorized() {
    if (closed) throw callerStopped();
    if (appletInspection || initKernel != null || shutdownTarget)
      throw denied("Ordinary application process capability not granted to this role");
    if (table.inspect(caller).state() != ProcessState.RUNNING)
      throw denied("Caller is not running");
  }

  void stopChild(long pid) {
    processAuthorized();
    if (processKernel == null || !children.containsKey(pid) || table.inspect(pid).parentPid() != caller)
      throw denied("Not an accepted direct child");
    processKernel.stopOwnedChild(caller, pid);
  }

  /** Internal pipeline cleanup stop: works even after owner.close() has set closed=true. */
  void stopOwnedStage(long pid) {
    if (processKernel == null || !children.containsKey(pid) || table.inspect(pid).parentPid() != caller)
      return;
    processKernel.stopOwnedChild(caller, pid);
  }

  void terminalCallerAuthorized() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Caller closed");
    if (terminalKernel == null || table.inspect(caller).state() != ProcessState.RUNNING)
      throw denied("Caller is not a running managed application");
  }

  private synchronized Object createGuestTerminal(int columns, int rows) {
    terminalCallerAuthorized();
    var created = terminalKernel.createGuestTerminal(caller, columns, rows);
    var endpoint = new GuestTerminalEndpoint(this, terminalKernel, vts, created.terminal());
    frontends.add(endpoint);
    return endpoint;
  }

  private JVK initKernel;
  private JVK kernel;
  private boolean shellCaller;
  private boolean scriptCaller;
  private String shellDispatcher = "";
  private List<Path> shellClasspath = List.of();
  private boolean shutdownTarget;
  private boolean appletInspection;
  private long inspectionOwner = -1;

  private JvkProcessApi forApplets(JVK owner) {
    kernel = owner;
    terminalKernel = owner;
    appletInspection = true;
    return this;
  }

  public JvkProcessApi(
      ProcessTable table,
      RuntimeProvider provider,
      Function<String, RuntimeProfile> profiles,
      VirtualTerminalService vts,
      long terminal,
      long caller,
      boolean allowed) {
    this.table = table;
    this.provider = provider;
    this.profiles = profiles;
    this.vts = vts;
    this.terminal = terminal;
    this.caller = caller;
    this.allowed = allowed;
  }

  JvkProcessApi forInit(JVK kernel) {
    this.initKernel = kernel;
    return this;
  }

  JvkProcessApi forShell(JVK kernel) {
    var request = table.inspect(caller).request();
    String entry = request.argv().get(0);
    int separator = entry.indexOf(':');
    return forShell(kernel, separator > 0 ? entry.substring(0, separator) : "", request.classpath());
  }

  private JvkProcessApi forShell(JVK kernel, String dispatcher, List<Path> classpath) {
    this.kernel = kernel;
    shellCaller = true;
    shellDispatcher = dispatcher;
    shellClasspath = List.copyOf(classpath);
    return this;
  }

  JvkProcessApi forScript(JVK kernel, List<Path> bootClasspath) {
    this.kernel = kernel;
    this.processKernel = kernel;
    this.scriptCaller = true;
    this.shellDispatcher = "tbox";
    this.shellClasspath = List.copyOf(bootClasspath);
    return this;
  }

  boolean shellCaller() { return shellCaller; }

  boolean scriptCaller() { return scriptCaller; }

  void bindScriptLoop(org.espressh.runtime.nodelibs.NodeHostLoop loop) {
    this.scriptLoop = loop;
  }

  boolean distributionRole() {
    return initKernel != null || shellCaller || scriptCaller || shutdownTarget || appletInspection;
  }

  private JvkProcessApi forShutdown(JVK kernel) {
    this.kernel = kernel;
    shutdownTarget = true;
    return this;
  }

  private void initAuthorized() {
    if (closed) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Init capability closed");
    }
    if (initKernel == null) {
      throw denied("Init capability not granted");
    }
    if (table.inspect(caller).state() != ProcessState.RUNNING) {
      throw denied("Caller is not running");
    }
  }

  private Object createTerminal(Value request) {
    initAuthorized();
    var shell = snapshot(request);
    rejectLifecycleRedirection(shell);
    var terminal = initKernel.createTerminal(caller, shell);
    return immutable(
        Map.of(
            "terminalId",
            terminal.terminal().id(),
            "rootPid",
            terminal.execution().process().pid()));
  }

  int runOneShotScript(Value request) {
    initAuthorized();
    var script = snapshot(request);
    rejectLifecycleRedirection(script);
    return initKernel.runOneShotScript(caller, script);
  }

  private void awaitShutdown() {
    initAuthorized();
    initKernel.awaitShutdown(caller, closeFuture);
  }

  @Override
  public Object getMember(String name) {
    if (name.equals("createTerminal") && terminalKernel != null) {
      return (ProxyExecutable) a -> {
        if (initKernel != null && a.length == 1) return createTerminal(a[0]);
        if (a.length != 2) throw new IllegalArgumentException("CONFIG_ERROR: expected columns, rows");
        return createGuestTerminal(a[0].asInt(), a[1].asInt());
      };
    }
    if (initKernel != null) {
      if (name.equals("createTerminal")) {
        return (ProxyExecutable)
            a -> {
              requireOne(a);
              return createTerminal(a[0]);
            };
      }
      if (name.equals("awaitShutdown")) {
        return (ProxyExecutable)
            a -> {
              if (a.length != 0) {
                throw new IllegalArgumentException("CONFIG_ERROR: expected no arguments");
              }
              awaitShutdown();
              return null;
            };
      }
    }
    if (shutdownTarget) {
      return name.equals("requestShutdown")
          ? (ProxyExecutable)
              a -> {
                requireNone(a);
                requestShutdown();
                return null;
              }
          : null;
    }
    return switch (name) {
      case "startProcess" -> (ProxyExecutable) a -> {
        requireOne(a);
        try { return startProcess(a[0]); }
        catch (IOException invalid) { throw new UncheckedIOException(invalid); }
      };
      case "kill" -> (ProxyExecutable) a -> {
        requireOne(a);
        if (!a[0].fitsInLong() || a[0].asLong() <= 0)
          throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected a positive PID");
        return kill(a[0].asLong());
      };
      case "runtimeList" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                authorize();
                if (kernel == null) throw denied("Runtime query not granted");
                return runtimeList();
              };
      case "processList" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                return processList();
              };
      case "terminalState" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                authorize();
                return immutable(Map.of("root", vts.root(terminal) == caller));
              };
      case "tryCloseTerminal" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                authorize();
                if (kernel == null) {
                  throw denied("JVK lifecycle not granted");
                }
                return kernel.tryCloseTerminal(caller, terminal);
              };
      case "requestShutdown" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                requestShutdown();
                return null;
              };
      case "spawn" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                return spawn(snapshot(a[0]));
              };
      case "waitOutcome" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                return outcome(waitOutcome(a[0].asLong()));
              };
      case "runApplet" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                return runApplet(snapshot(a[0]));
              };
      default -> null;
    };
  }

  @Override
  public Object getMemberKeys() {
    return initKernel != null
        ? new String[] {"createTerminal", "awaitShutdown"}
        : shutdownTarget
            ? new String[] {"requestShutdown"}
            : new String[] {
              "createTerminal",
              "runtimeList",
              "processList",
              "kill",
              "spawn",
              "startProcess",
              "waitOutcome",
              "runApplet",
              "terminalState",
              "tryCloseTerminal",
              "requestShutdown"
            };
  }

  @Override
  public boolean hasMember(String name) {
    return initKernel != null
        ? Set.of("createTerminal", "awaitShutdown").contains(name)
        : shutdownTarget
            ? name.equals("requestShutdown")
            : Set.of(
                    "createTerminal",
                    "runtimeList",
                    "processList",
                    "kill",
                    "spawn",
                    "startProcess",
                    "waitOutcome",
                    "runApplet",
                    "terminalState",
                    "tryCloseTerminal",
                    "requestShutdown")
                .contains(name);
  }

  @Override
  public void putMember(String key, Value value) {
    throw denied("sys is immutable");
  }

  private static void requireOne(Value[] args) {
    if (args.length != 1) {
      throw new IllegalArgumentException("CONFIG_ERROR: expected one argument");
    }
  }

  private static void requireNone(Value[] args) {
    if (args.length != 0) {
      throw new IllegalArgumentException("CONFIG_ERROR: expected no arguments");
    }
  }

  private void requestShutdown() {
    if (shutdownTarget) {
      if (closed) {
        throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Caller closed");
      }
      if (table.inspect(caller).state() != ProcessState.RUNNING
          || table.inspect(table.inspect(caller).parentPid()).state() != ProcessState.RUNNING
          || vts.foreground(terminal) != table.inspect(caller).parentPid()) {
        throw denied("Caller is not running foreground");
      }
    } else {
      authorize();
    }
    if (kernel == null) {
      throw denied("Shutdown capability not granted");
    }
    kernel.requestShutdown(java.time.Duration.ofSeconds(10));
  }

  private synchronized void authorize() {
    if (closed) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "RESOURCE_CLOSED: caller closed");
    }
    if (!allowed) {
      throw denied("Process capability not granted");
    }
    if (table.inspect(caller).state() != ProcessState.RUNNING) {
      throw denied("Caller is not running");
    }
    if (vts.foreground(terminal) != caller) {
      throw denied("Caller is not foreground");
    }
  }

  private static KernelException denied(String message) {
    return new KernelException(ErrorCode.ACCESS_DENIED, "ACCESS_DENIED: " + message);
  }

  private synchronized boolean kill(long pid) {
    synchronized (table) {
      authorize();
      if (kernel == null) throw denied("Stop capability not granted");
      if (pid == 1) throw denied("Use shutdown for PID 1");
      if (pid == caller) throw denied("Use exit for the current shell");
      return kernel.kill(pid);
    }
  }

  synchronized Object scriptRuntimeList() {
    processAuthorized();
    if (!scriptCaller || kernel == null) throw denied("Script runtime query not granted");
    return runtimeList();
  }

  synchronized Object scriptProcessList() {
    processAuthorized();
    if (!scriptCaller) throw denied("Script process query not granted");
    return processListProjection();
  }

  /** Internal shell/script pipeline entry (v0.2 M1/M2); not exposed on public jvk-api or guest sys. */
  ProxyObject startPipeline(Value specValue) {
    ManagedPipeline.Spec spec = parsePipelineSpec(specValue);
    ManagedPipeline pipeline = startPipeline(spec);
    return scriptCaller ? pipeline.handle(false, scriptLoop) : pipeline.handle(true, null);
  }

  ManagedPipeline startPipeline(ManagedPipeline.Spec spec) {
    return startPipeline(spec, null);
  }

  ManagedPipeline startPipeline(
      ManagedPipeline.Spec spec, ManagedPipeline.StageStarter customStarter) {
    List<ManagedPipeline.PreparedStage> preparedStages;
    ProcessIo effectiveOutput;
    JVK childKernel;
    ManagedPipeline.StageStarter starter;
    CompletableFuture<ManagedPipeline.Stop> stopSignal = ManagedPipeline.newStopSignal();
    Runnable stopHook = () -> ManagedPipeline.signalOwnerClosed(stopSignal);
    CompletableFuture<Void> startGate = new CompletableFuture<>();

    synchronized (this) {
      processAuthorized();
      if (scriptCaller && scriptLoop != null && (scriptLoop.exitRequested() || scriptLoop.isClosing())) {
        throw callerStopped();
      }
      if (!shellCaller && !scriptCaller) {
        throw denied("Pipeline execution requires shell or script authority");
      }
      if (spec.foreground()) {
        if (!shellCaller) {
          throw denied("Scripts cannot request foreground pipelines");
        }
        if (terminal < 0 || vts.foreground(terminal) != caller || vts.closing(terminal)) {
          throw denied("Foreground pipeline requires the running foreground shell");
        }
      }
      effectiveOutput = effectiveIo;
      if (!spec.foreground() && effectiveOutput == null) {
        throw denied("Caller IO is not initialized");
      }
      List<LaunchRequest> rawStages = spec.stages();
      int n = rawStages.size();
      preparedStages = new ArrayList<>(n);
      String ownerDispatcher = shellDispatcher;
      for (int i = 0; i < n; i++) {
        LaunchRequest req = rawStages.get(i);
        if (i < n - 1 && req.redirectsOutput()) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Only the last pipeline stage may redirect output");
        }
        preparedStages.add(preparePipelineStage(req, n, ownerDispatcher));
      }
      processAuthorized();
      if (scriptCaller && scriptLoop != null && (scriptLoop.exitRequested() || scriptLoop.isClosing())) {
        throw callerStopped();
      }
      if (spec.foreground() && (vts.foreground(terminal) != caller || vts.closing(terminal))) {
        throw denied("Foreground pipeline requires the running foreground shell");
      }
      // Register stop hook and in-flight gate BEFORE stage 0 spawns so owner close cancels dispatch.
      activePipelineStopHooks.add(stopHook);
      inFlightPipelineStarts.add(startGate);
      childKernel = processKernel != null ? processKernel : kernel;
      starter =
          customStarter != null
              ? customStarter
              : (idx, rec, stage, io, childApi) ->
                  provider.start(
                      rec,
                      stage.launch() == null ? stage.profile() : null,
                      io,
                      childApi,
                      stage.launch());
    }

    Runnable unregisterHook = () -> activePipelineStopHooks.remove(stopHook);
    try {
      ManagedPipeline pipeline =
          ManagedPipeline.start(
              this,
              kernel,
              vts,
              caller,
              spec.foreground() ? terminal : -1L,
              effectiveOutput,
              spec,
              preparedStages,
              table,
              stopSignal,
              unregisterHook,
              (idx, pid) -> {
                var stage = preparedStages.get(idx);
                var childApi =
                    new JvkProcessApi(
                        table,
                        provider,
                        profiles,
                        vts,
                        spec.foreground() ? terminal : -1L,
                        pid,
                        false);
                if (stage.tshScript()) {
                  childApi.forScript(kernel, stage.request().classpath());
                } else if (stage.tboxReadOnly()) {
                  childApi.appletInspection = true;
                  childApi.inspectionOwner = caller;
                  childApi.kernel = kernel;
                } else if (stage.python()) {
                  if (childKernel != null) childApi.forManagedProcesses(childKernel);
                } else if (stage.launch() == null && terminalKernel != null) {
                  childApi.forTerminals(terminalKernel);
                }
                return childApi;
              },
              (idx, rec, stage, io, childApi) -> {
                var exec = starter.start(idx, rec, stage, io, childApi);
                children.put(rec.pid(), exec.cleanupCompletion());
                return exec;
              });
      activePipelines.add(pipeline);
      if (pipeline.isFinished()) {
        activePipelines.remove(pipeline);
      } else if (isClosing()) {
        pipeline.ownerClosed();
      }
      return pipeline;
    } finally {
      inFlightPipelineStarts.remove(startGate);
      startGate.complete(null);
    }
  }

  private ManagedPipeline.PreparedStage preparePipelineStage(
      LaunchRequest request, int totalStages, String ownerDispatcher) {
    String entry = request.argv().get(0);
    if (JavaScriptRuntime.isInitEntry(entry)) {
      throw denied(entry + " is reserved for PID 1");
    }
    if (JavaScriptRuntime.isShellEntry(entry)
        || JavaScriptRuntime.TBOX_SHUTDOWN_ENTRY.equals(entry)
        || JavaScriptRuntime.TBOX_TOP_ENTRY.equals(entry)
        || (!ownerDispatcher.isEmpty()
            && (entry.equals(ownerDispatcher + ":tsh")
                || entry.equals(ownerDispatcher + ":esh")
                || entry.equals(ownerDispatcher + ":shutdown")))) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "Terminal lifecycle target cannot run in a pipeline: " + entry);
    }
    if (JavaScriptRuntime.isScriptEntry(entry)) {
      boolean distribution =
          (allowed || scriptCaller)
              && kernel != null
              && !ownerDispatcher.isEmpty()
              && ("tbox".equals(ownerDispatcher) || "js".equals(ownerDispatcher))
              && kernel.sameDistribution(shellClasspath, request);
      if (!distribution) {
        throw denied(entry + " requires TBox shell or script authority");
      }
      var launch = provider.prepareTshScript(request, request.classpath().get(0), null);
      return new ManagedPipeline.PreparedStage(request, null, launch, false, false, true);
    }
    boolean python = entry.equals(RuntimeProvider.PYTHON_ENTRY);
    boolean wasm = entry.equals(RuntimeProvider.WASM_ENTRY);
    boolean js = entry.equals(RuntimeProvider.JAVASCRIPT_ENTRY);
    if (python || wasm || js) {
      String language = python ? "Python" : wasm ? "WebAssembly" : "JavaScript";
      if (!request.classpath().isEmpty()
          || !request.runtimeId().equals(table.inspect(caller).request().runtimeId())) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, language + " takes no Java runtime or classpath");
      }
      LaunchRequest normalized =
          new LaunchRequest(
              entry,
              request.argv(),
              request.cwd(),
              request.environment(),
              List.of(),
              request.stdoutPath(),
              request.stdoutAppend(),
              request.stderrPath(),
              request.stderrAppend());
      JvpRuntime.Launch launch;
      if (js) {
        launch = provider.prepareJavaScript(normalized, null);
      } else if (wasm) {
        launch = provider.prepareWasm(normalized, null);
      } else {
        launch = provider.preparePython(normalized, null, pid -> {}, pid -> {});
        if (totalStages > 1
            && launch instanceof PythonRuntime.Launch py
            && py.invocation().mode() == PythonRuntime.Mode.REPL) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Python REPL cannot run in a multi-stage pipeline");
        }
      }
      return new ManagedPipeline.PreparedStage(normalized, null, launch, false, python, false);
    }
    if (JavaScriptRuntime.isTboxAppletEntry(entry)) {
      boolean distribution =
          (allowed || scriptCaller)
              && kernel != null
              && !ownerDispatcher.isEmpty()
              && ("tbox".equals(ownerDispatcher) || "js".equals(ownerDispatcher))
              && kernel.sameDistribution(shellClasspath, request);
      if (!distribution) {
        throw denied(entry + " requires TBox shell or script authority");
      }
      var launch = provider.prepareTboxApplet(request, request.classpath().get(0), null);
      boolean readOnlyPs = JavaScriptRuntime.TBOX_PS_ENTRY.equals(entry);
      return new ManagedPipeline.PreparedStage(request, null, launch, readOnlyPs, false, false);
    }
    // Java (Espresso) stage
    if (!EspressoRuntime.isAvailable()) {
      throw new KernelException(
          ErrorCode.COMMAND_NOT_AVAILABLE, "Espresso (Java) runtime is not installed");
    }
    var prepared =
        allowed && kernel != null
            ? kernel.prepareLaunch(request)
            : JavaInvocation.prepare(
                request,
                this::profile,
                home -> {
                  throw denied("Guest JavaHome selection requires JVK authority");
                });
    return new ManagedPipeline.PreparedStage(
        prepared.request(), prepared.profile(), null, false, false, false);
  }

  private ManagedPipeline.Spec parsePipelineSpec(Value value) {
    if (value == null || !value.hasMembers()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Pipeline spec must be an object");
    }
    Value stagesVal = value.getMember("stages");
    if (stagesVal == null || !stagesVal.hasArrayElements() || stagesVal.getArraySize() <= 0) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "Pipeline spec requires a non-empty stages array");
    }
    long count = stagesVal.getArraySize();
    if (count > 64) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Pipeline stage count exceeds limit (64)");
    }
    List<LaunchRequest> stages = new ArrayList<>((int) count);
    for (long i = 0; i < count; i++) {
      stages.add(snapshot(stagesVal.getArrayElement(i)));
    }
    byte[] stdinBytes = null;
    Value stdinVal = value.getMember("stdinBytes");
    if (stdinVal != null && !stdinVal.isNull()) {
      if (stdinVal.isString()) {
        stdinBytes = stdinVal.asString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
      } else if (stdinVal.hasArrayElements()) {
        long len = stdinVal.getArraySize();
        if (len > ManagedPipeline.MAX_CAPTURE_BYTES_LIMIT) {
          throw new KernelException(ErrorCode.CONFIG_ERROR, "stdinBytes exceeds maximum size");
        }
        stdinBytes = new byte[(int) len];
        for (long i = 0; i < len; i++) {
          stdinBytes[(int) i] = (byte) stdinVal.getArrayElement(i).asInt();
        }
      } else {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "stdinBytes must be null, a string, or a byte array");
      }
    }
    Value stdoutModeVal = value.getMember("stdoutMode");
    ManagedPipeline.StreamMode stdoutMode =
        ManagedPipeline.StreamMode.parse(
            stdoutModeVal != null && !stdoutModeVal.isNull() ? stdoutModeVal.asString() : null,
            ManagedPipeline.StreamMode.INHERIT);
    Value stderrModeVal = value.getMember("stderrMode");
    ManagedPipeline.StreamMode stderrMode =
        ManagedPipeline.StreamMode.parse(
            stderrModeVal != null && !stderrModeVal.isNull() ? stderrModeVal.asString() : null,
            ManagedPipeline.StreamMode.INHERIT);
    int maxCaptureBytes = ManagedPipeline.DEFAULT_MAX_CAPTURE_BYTES;
    Value maxVal = value.getMember("maxCaptureBytes");
    if (maxVal != null && !maxVal.isNull()) {
      if (!maxVal.fitsInInt()) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid maxCaptureBytes");
      }
      maxCaptureBytes = maxVal.asInt();
    }
    boolean foreground = false;
    Value fgVal = value.getMember("foreground");
    if (fgVal != null && !fgVal.isNull()) {
      if (!fgVal.isBoolean()) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "foreground must be a boolean");
      }
      foreground = fgVal.asBoolean();
    }
    return new ManagedPipeline.Spec(
        stages, stdinBytes, stdoutMode, stderrMode, maxCaptureBytes, foreground);
  }

  public long spawn(LaunchRequest request) {
    synchronized (this) {
      processAuthorized();
      String entry = request.argv().get(0);
      if (JavaScriptRuntime.isInitEntry(entry))
        throw denied(entry + " is reserved for PID 1");
      boolean python = entry.equals(RuntimeProvider.PYTHON_ENTRY);
      boolean wasm = entry.equals(RuntimeProvider.WASM_ENTRY);
      boolean script = python || wasm || entry.equals(RuntimeProvider.JAVASCRIPT_ENTRY);
      boolean tboxApplet = JavaScriptRuntime.isTboxAppletEntry(entry);
      boolean tboxScript = JavaScriptRuntime.isScriptEntry(entry);
      String language = python ? "Python" : wasm ? "WebAssembly" : "JavaScript";
      JvpRuntime.Launch scriptLaunch = null;
      RuntimeProfile profile = null;
      if (script) {
        scriptLaunch = prepareScriptLaunch(request, entry, language);
        request = new LaunchRequest(entry, request.argv(), request.cwd(), request.environment(),
            List.of(), request.stdoutPath(), request.stdoutAppend(),
            request.stderrPath(), request.stderrAppend());
      } else if (tboxScript) {
        if (!shellCaller || !allowed || kernel == null
            || !("tbox".equals(shellDispatcher) || "js".equals(shellDispatcher))
            || !kernel.sameDistribution(shellClasspath, request)) {
          throw denied(entry + " requires foreground TBox shell authority");
        }
        scriptLaunch = provider.prepareTshScript(request, request.classpath().get(0), null);
      } else {
        if (!allowed && (!request.runtimeId().equals(table.inspect(caller).request().runtimeId())
            || JavaInvocation.selectsHome(request)))
          throw denied("Ordinary child must use its caller's Guest runtime");
        var prepared = allowed && kernel != null ? kernel.prepareLaunch(request)
            : JavaInvocation.prepare(request, this::profile,
                home -> { throw denied("Guest JavaHome selection requires JVK authority"); });
        request = prepared.request();
        profile = prepared.profile();
        rejectLifecycleRedirection(request);
      }
      synchronized (table) {
        processAuthorized();
        if (script && (vts.foreground(terminal) != caller || vts.closing(terminal)))
          throw denied(language + " launch requires the running foreground shell");
        String ownerDispatcher = shellDispatcher;
        boolean distribution = !script && allowed && kernel != null && !ownerDispatcher.isEmpty()
            && kernel.sameDistribution(shellClasspath, request);
        boolean jsDistribution =
            distribution && ("tbox".equals(ownerDispatcher) || "js".equals(ownerDispatcher));
        boolean nested =
            distribution && (request.argv().get(0).equals(ownerDispatcher + ":tsh")
                || request.argv().get(0).equals(ownerDispatcher + ":esh"))
            || jsDistribution && JavaScriptRuntime.isShellEntry(request.argv().get(0));
        if (!nested && JavaScriptRuntime.isShellEntry(request.argv().get(0)))
          throw denied(request.argv().get(0) + " requires foreground shell authority");
        boolean tboxShutdown = jsDistribution && JavaScriptRuntime.TBOX_SHUTDOWN_ENTRY.equals(entry);
        boolean shutdown = tboxShutdown
            || (distribution && request.argv().get(0).equals(ownerDispatcher + ":shutdown"));
        if (tboxApplet && (!jsDistribution || vts.foreground(terminal) != caller || vts.closing(terminal)))
          throw denied(entry + " requires foreground TBox shell authority");
        if (tboxScript && (vts.foreground(terminal) != caller || vts.closing(terminal)))
          throw denied(entry + " requires foreground TBox shell authority");
        boolean tboxForeground = tboxApplet && !tboxShutdown;
        boolean outputApplet = !tboxApplet && !tboxScript && distribution && request.redirectsOutput()
            && request.argv().get(0).startsWith(ownerDispatcher + ":");
        boolean foregroundChild = nested || script || tboxForeground || tboxScript;
        var child = table.spawn(caller, request);
        boolean foregroundAttached = false;
        try {
          // Output inheritance grants neither terminal input nor foreground/control authority.
          var output = effectiveIo;
          if (!script && !tboxForeground && !tboxScript && output == null) throw denied("Caller IO is not initialized");
          var childApi = new JvkProcessApi(table, provider, profiles, vts,
              foregroundChild || shutdown ? terminal : -1, child.pid(), nested);
          if (!script && !tboxApplet && !tboxScript && terminalKernel != null) childApi.forTerminals(terminalKernel);
          if (entry.equals(RuntimeProvider.PYTHON_ENTRY)) {
            JVK childKernel = processKernel != null ? processKernel : kernel;
            if (childKernel != null) childApi.forManagedProcesses(childKernel);
          }
          if (outputApplet) {
            // The same distribution applet retains its shell's read-only process view.
            // This does not grant terminal input, foreground, spawn, kill or shutdown authority.
            childApi.appletInspection = true;
            childApi.inspectionOwner = caller;
            childApi.kernel = kernel;
          }
          if (tboxForeground) {
            // Foreground TBox applets (ps, top) receive strictly read-only processList inspection.
            childApi.appletInspection = true;
            childApi.kernel = kernel;
          }
          if (tboxScript) childApi.forScript(kernel, request.classpath());
          if (nested) childApi.forShell(kernel, ownerDispatcher, request.classpath());
          if (shutdown) childApi.forShutdown(kernel);
          if (nested || tboxForeground || tboxScript) {
            vts.pushForeground(terminal, caller, child.pid());
            foregroundAttached = true;
          }
          var childIo = foregroundChild ? vts.processIo(terminal, child.pid())
              : ProcessIo.background(output.out(), output.err());
          var launch = nested && JavaScriptRuntime.isShellEntry(request.argv().get(0))
              ? provider.prepareJavaScriptSystem(
                  JavaScriptRuntime.Role.SHELL,
                  request,
                  request.classpath().get(0))
              : tboxApplet
                  ? provider.prepareTboxApplet(request, request.classpath().get(0), null)
                  : scriptLaunch;
          var execution = provider.start(child, launch == null ? profile : null, childIo, childApi, launch);
          var completion = execution.cleanupCompletion();
          if (foregroundChild) {
            completion = completion.whenComplete((unused, failure) -> {
              if (failure == null) restoreForeground(child.pid());
            });
          }
          children.put(child.pid(), completion);
          return child.pid();
        } catch (RuntimeException | Error failure) {
          if (script || foregroundAttached) {
            try {
              vts.releaseProcessIo(terminal, child.pid());
              if (vts.foreground(terminal) == child.pid())
                vts.foregroundCompleted(terminal, child.pid());
            } catch (RuntimeException restoreFailure) {
              if (!(restoreFailure instanceof KernelException k && k.code() == ErrorCode.RESOURCE_CLOSED))
                failure.addSuppressed(restoreFailure);
            }
          }
          if (!child.state().terminal()) {
            child.requestStop();
            String target = script ? "Managed " + language : "Managed";
            child.confirm(ProcessOutcome.failed(ErrorCode.START_FAILED, target + " start failed"));
          }
          throw failure;
        }
      }
    }
  }

  private JvpRuntime.Launch prepareScriptLaunch(
      LaunchRequest request, String entry, String language) {
    if (!shellCaller || terminal < 0 || vts.foreground(terminal) != caller
        || vts.closing(terminal))
      throw denied(language + " launch requires the running foreground shell");
    if (!request.classpath().isEmpty()
        || !request.runtimeId().equals(table.inspect(caller).request().runtimeId()))
      throw new KernelException(ErrorCode.CONFIG_ERROR, language + " takes no Java runtime or classpath");
    LongConsumer foreground = pid -> vts.pushForegroundFromShell(terminal, caller, pid);
    if (entry.equals(RuntimeProvider.JAVASCRIPT_ENTRY))
      return provider.prepareJavaScript(request, foreground);
    if (entry.equals(RuntimeProvider.WASM_ENTRY))
      return provider.prepareWasm(request, foreground);
    return provider.preparePython(request, foreground, pid -> {
      try { vts.interruptCommandInput(terminal, pid); }
      catch (IOException | KernelException gone) { /* terminal closed during dispatch */ }
    }, pid -> vts.clearCommandInterrupt(terminal, pid));
  }

  private void restoreForeground(long pid) {
    try {
      vts.releaseProcessIo(terminal, pid);
      vts.foregroundCompleted(terminal, pid);
    } catch (KernelException gone) {
      if (gone.code() != ErrorCode.RESOURCE_CLOSED) throw gone;
    }
  }

  public ProcessOutcome waitOutcome(long pid) {
    processAuthorized();
    var process = table.inspect(pid);
    if (process.parentPid() != caller) {
      throw denied("Not a direct child");
    }
    var completion = children.get(pid);
    if (completion == null) {
      throw denied("Not an accepted application child");
    }
    try {
      try {
        CompletableFuture.anyOf(completion, closeFuture).get();
      } catch (ExecutionException failure) {
        if (closed || closeFuture.isDone()) {
          throw callerStopped();
        }
        throw failure;
      }
      if (closed || closeFuture.isDone()) {
        throw callerStopped();
      }
      return process.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new KernelException(ErrorCode.SOURCE_CLOSED, "Wait interrupted");
    } catch (ExecutionException failure) {
      throw new KernelException(ErrorCode.START_FAILED, "Child cleanup failed for PID " + pid,
          failure.getCause());
    }
  }

  ProcessHandler pythonProcessHandler(Path callerExecutable) {
    if (processKernel == null || callerExecutable == null) return null;
    return cmd -> startPythonSubprocess(cmd, callerExecutable);
  }

  private Process startPythonSubprocess(ProcessHandler.ProcessCommand cmd, Path callerExecutable)
      throws IOException {
    synchronized (this) {
      processAuthorized();
      if (processKernel == null || effectiveIo == null)
        throw new IOException("Managed Python subprocess service is unavailable");
      List<String> command = cmd.getCommand();
      if (command == null || command.size() < 2)
        throw new IOException("Managed Python subprocess requires --version, -c, or a .py script");
      for (String arg : command) {
        if (arg == null || arg.indexOf('\0') >= 0)
          throw new IOException("Invalid subprocess argument");
      }
      Path callerCwd = table.inspect(caller).request().cwd();
      String dir = cmd.getDirectory();
      Path cwd;
      try {
        cwd = (dir == null || dir.isEmpty()) ? callerCwd : callerCwd.resolve(dir).normalize();
      } catch (java.nio.file.InvalidPathException invalid) {
        throw new IOException("Invalid subprocess working directory: " + dir, invalid);
      }
      if (!Files.isDirectory(cwd)) throw new IOException("Not a directory: " + cwd);
      Path requested;
      try {
        requested = cwd.resolve(command.get(0)).toAbsolutePath().normalize();
      } catch (java.nio.file.InvalidPathException invalid) {
        throw new IOException("Invalid subprocess executable: " + command.get(0), invalid);
      }
      if (!requested.equals(callerExecutable.toAbsolutePath().normalize()))
        throw new IOException(
            "Only the current managed Python launcher is supported: " + command.get(0));
      Map<String, String> env = new LinkedHashMap<>();
      Map<String, String> rawEnv = cmd.getEnvironment();
      if (rawEnv != null) {
        for (var entry : rawEnv.entrySet()) {
          String k = entry.getKey(), v = entry.getValue();
          if (k == null || v == null || k.isEmpty() || k.indexOf('=') >= 0
              || k.indexOf('\0') >= 0 || v.indexOf('\0') >= 0)
            throw new IOException("Invalid subprocess environment entry");
          env.put(k, v);
        }
      }
      ProcessHandler.Redirect inR = cmd.getInputRedirect();
      ProcessHandler.Redirect outR = cmd.getOutputRedirect();
      ProcessHandler.Redirect errR = cmd.getErrorRedirect();
      if ((inR != ProcessHandler.Redirect.PIPE && inR != ProcessHandler.Redirect.INHERIT)
          || (outR != ProcessHandler.Redirect.PIPE && outR != ProcessHandler.Redirect.INHERIT)
          || (errR != ProcessHandler.Redirect.PIPE && errR != ProcessHandler.Redirect.INHERIT))
        throw new IOException("Unsupported subprocess stream redirect");
      boolean pipeIn = inR == ProcessHandler.Redirect.PIPE;
      boolean pipeOut = outR == ProcessHandler.Redirect.PIPE;
      boolean merged = pipeOut && cmd.isRedirectErrorStream();
      boolean pipeErr = !merged && errR == ProcessHandler.Redirect.PIPE;
      var argv = new ArrayList<String>(command.size());
      argv.add(RuntimeProvider.PYTHON_ENTRY);
      argv.addAll(command.subList(1, command.size()));
      var childRequest = new LaunchRequest(
          RuntimeProvider.PYTHON_ENTRY, List.copyOf(argv), cwd, env, List.of());
      JvpRuntime.Launch launch;
      try {
        launch = provider.preparePython(childRequest, pid -> {}, pid -> {}, pid -> {});
      } catch (KernelException invalid) {
        throw new IOException(invalid.getMessage(), invalid);
      }
      if (launch instanceof PythonRuntime.Launch py
          && py.invocation().mode() == PythonRuntime.Mode.REPL)
        throw new IOException("Managed Python subprocess does not support REPL mode");
      synchronized (table) {
        processAuthorized();
        var child = table.spawn(caller, childRequest);
        ManagedPythonProcess.Pipes pipes = null;
        try {
          pipes = new ManagedPythonProcess.Pipes(pipeIn, pipeOut, pipeErr, merged);
          var childApi = new JvkProcessApi(table, provider, profiles, vts, -1, child.pid(), false)
              .forManagedProcesses(processKernel);
          childApi.processIoAbort = pipes::abort;
          var execution = provider.start(child, null, pipes.childIo(effectiveIo), childApi, launch);
          var proc = new ManagedPythonProcess(this, child, execution, pipes);
          children.put(child.pid(), execution.cleanupCompletion());
          pythonProcesses.add(proc);
          execution.cleanupCompletion().thenRun(() -> pythonProcesses.remove(proc));
          return proc;
        } catch (RuntimeException | Error failure) {
          if (pipes != null) pipes.abort();
          if (!child.state().terminal())
            child.confirm(
                ProcessOutcome.failed(ErrorCode.START_FAILED, "Managed Python subprocess failed"));
          throw failure;
        }
      }
    }
  }

  private Object startProcess(Value value) throws IOException {
    synchronized (this) {
      processAuthorized();
      if (processKernel == null || environmentSnapshot == null)
        throw new IOException("Managed process service is unavailable");
      var current = table.inspect(caller).request();
      RuntimeProfile runtime = profile(current.runtimeId());
      LaunchRequest request = ManagedProcessCommand.parse(value, current, runtime, environmentSnapshot.get());
      Value merge = value.getMember("mergeError");
      if (merge == null || !merge.isBoolean()) throw new IOException("Expected mergeError boolean");
      boolean merged = merge.asBoolean();
      synchronized (table) {
        processAuthorized();
        // Validation above must finish before either a PID or pipe is allocated.
        var child = table.spawn(caller, request);
        ManagedProcessEndpoint.Pipes pipes = null;
        try {
          pipes = new ManagedProcessEndpoint.Pipes(merged);
          var childApi = new JvkProcessApi(table, provider, profiles, vts, -1, child.pid(), false)
              .forTerminals(processKernel);
          childApi.processIoAbort = pipes::abort;
          var execution = provider.start(child, runtime, pipes.childIo(), childApi);
          var endpoint = new ManagedProcessEndpoint(this, child, execution, pipes);
          children.put(child.pid(), execution.cleanupCompletion());
          processEndpoints.add(endpoint);
          // Completed writers already supply EOF. Let the Guest Process alone
          // retain pending output instead of retaining all pipe buffers for the owner lifetime.
          execution.cleanupCompletion().thenRun(() -> processEndpoints.remove(endpoint));
          return endpoint;
        } catch (RuntimeException | Error failure) {
          if (pipes != null) pipes.abort();
          if (!child.state().terminal()) child.confirm(ProcessOutcome.failed(ErrorCode.START_FAILED, "Managed start failed"));
          throw failure;
        }
      }
    }
  }

  /** @deprecated Use {@link #spawn(LaunchRequest)} and {@link #waitOutcome(long)} for new launches. */
  @Deprecated
  public int runApplet(LaunchRequest request) {
    if (request.redirectsOutput()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR,
          "Output redirection requires a new managed JVP");
    }
    if (JavaInvocation.selectsHome(request)) {
      throw new KernelException(ErrorCode.CONFIG_ERROR,
          "Explicit Guest JavaHome requires a new managed JVP");
    }
    TerminalAppletWorker selected;
    List<String> argv = new ArrayList<>(request.argv());
    String entry = argv.remove(0);
    int colon = entry.indexOf(':');
    if (colon < 1) {
      throw new KernelException(
          ErrorCode.ENTRY_NOT_FOUND, "ENTRY_NOT_FOUND: missing applet target");
    }
    String className = entry.substring(0, colon), target = entry.substring(colon + 1);
    argv.add(0, target);
    if (Set.of("init", "esh", "tsh", "shutdown").contains(target)) {
      throw denied("Target cannot run in worker");
    }
    synchronized (this) {
      synchronized (table) {
        authorize();
        if (worker == null) {
          if (workerSnapshot != null) {
            throw new KernelException(
                ErrorCode.RESOURCE_CLOSED, "RESOURCE_CLOSED: worker terminated");
          }
          RuntimeProfile profile = profile(request.runtimeId());
          workerSnapshot = request;
          dispatcher = className;
          var process =
              table.spawn(
                  caller,
                  new LaunchRequest(
                      request.runtimeId(),
                      List.of(className),
                      request.cwd(),
                      request.environment(),
                      request.classpath()));
          var execution =
              provider.startAppletWorker(
                  process,
                  profile,
                  vts.processIo(terminal, process.pid()),
                  new JvkProcessApi(table, provider, profiles, vts, terminal, process.pid(), false)
                      .forApplets(kernel));
          worker = new TerminalAppletWorker(vts, terminal, caller, execution);
        } else if (!compatible(request, className)) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "CONFIG_ERROR: worker launch snapshot mismatch");
        }
        selected = worker;
      }
    }
    try {
      return selected.invoke(argv, request.cwd(), request.environment()).get();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new KernelException(ErrorCode.SOURCE_CLOSED, "Applet wait interrupted");
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof KernelException kernelFailure) {
        throw kernelFailure;
      }
      String message = String.valueOf(cause.getMessage());
      ErrorCode code =
          message.contains("ENTRY_NOT_FOUND:") ? ErrorCode.ENTRY_NOT_FOUND : ErrorCode.START_FAILED;
      throw new KernelException(code, code + ": applet invocation failed: " + message);
    }
  }

  private boolean compatible(LaunchRequest r, String entry) {
    return dispatcher.equals(entry)
        && workerSnapshot.runtimeId().equals(r.runtimeId())
        && workerSnapshot.classpath().equals(r.classpath());
  }

  private Object runtimeList() {
    Object[] rows =
        kernel.runtimeProfiles().stream()
            .map(
                p ->
                    immutable(
                        Map.of(
                            "id",
                            p.id(),
                            "version",
                            p.version(),
                            "vendor",
                            p.vendor(),
                            "javaHome",
                            p.javaHome().toString())))
            .toArray();
    return immutable(
        Map.of(
            "hostVersion",
            System.getProperty("java.version"),
            "hostJavaHome",
            System.getProperty("java.home"),
            "espressoVersion",
            kernel.espressoVersion(),
            "languages",
            immutableArray(kernel.installedLanguages().toArray()),
            "runtimes",
            immutableArray(rows)));
  }

  private static ProxyArray immutableArray(Object[] rows) {
    return new ProxyArray() {
      public Object get(long i) {
        return rows[Math.toIntExact(i)];
      }

      public long getSize() {
        return rows.length;
      }

      public void set(long i, Value value) {
        throw denied("Projection is immutable");
      }
    };
  }

  private Object processList() {
    synchronized (this) {
      if (closed || (!allowed && !appletInspection)) {
        throw denied("Process inspection not granted");
      }
      long foreground = inspectionOwner >= 0 ? inspectionOwner : caller;
      long inspectionTerminal = inspectionOwner >= 0
          ? kernel.processTerminal(inspectionOwner) : terminal;
      boolean ownerRunning =
          inspectionOwner >= 0 && table.inspect(inspectionOwner).state() == ProcessState.RUNNING;
      boolean terminalOk;
      if (inspectionTerminal >= 0) {
        long activeFg = vts.foreground(inspectionTerminal);
        terminalOk =
            activeFg == foreground
                || (appletInspection
                    && (activeFg == caller
                        || (activeFg > 0 && table.inspect(activeFg).parentPid() == foreground)));
      } else {
        terminalOk = appletInspection && ownerRunning;
      }
      if (table.inspect(caller).state() != ProcessState.RUNNING
          || (inspectionOwner >= 0 && !ownerRunning)
          || !terminalOk) {
        throw denied("Caller is not running foreground");
      }
    }
    return processListProjection();
  }

  private Object processListProjection() {
    Object[] rows =
        table.records().stream()
            .map(
                p ->
                    immutable(
                        Map.of(
                            "terminalId",
                            kernel == null
                                ? (p.pid() == caller ? terminal : -1L)
                                : kernel.processTerminal(p.pid()),
                            "pid",
                            p.pid(),
                            "parentPid",
                            p.parentPid(),
                            "state",
                            p.state().name(),
                            "runtimeId",
                            p.request().runtimeId(),
                            "command",
                            String.join(" ", p.request().argv()))))
            .toArray();
    return new ProxyArray() {
      public Object get(long i) {
        return rows[Math.toIntExact(i)];
      }

      public long getSize() {
        return rows.length;
      }

      public void set(long i, Value value) {
        throw denied("Projection is immutable");
      }
    };
  }

  private RuntimeProfile profile(String id) {
    RuntimeProfile result = profiles.apply(id);
    if (result == null) {
      throw new KernelException(ErrorCode.RUNTIME_NOT_FOUND, "RUNTIME_NOT_FOUND: " + id);
    }
    return result;
  }

  private static KernelException callerStopped() {
    return new KernelException(ErrorCode.SOURCE_CLOSED, "SOURCE_CLOSED: caller stopped");
  }

  public synchronized long workerPid() {
    return worker == null ? -1 : worker.workerPid();
  }

  public void interruptWorker() {
    TerminalAppletWorker w;
    synchronized (this) {
      w = worker;
    }
    if (w != null) {
      w.interrupt();
    }
  }

  @Override
  public void close() {
    TerminalAppletWorker w;
    boolean first;
    synchronized (this) {
      first = !closed;
      if (first) { closed = true; closingThread = Thread.currentThread(); }
      else if (closingThread == Thread.currentThread()) return;
      w = worker;
    }
    if (!first) { ownedCleanup.join(); return; }
    // Complete outside the lock, before owned cleanup can block.
    closeFuture.complete(null);
    try {
      var pipelineSnapshot = new java.util.LinkedHashSet<>(activePipelines);
      for (var endpoint : processEndpoints) endpoint.ownerClosed();
      for (var proc : pythonProcesses) proc.ownerClosed();
      for (var hook : activePipelineStopHooks) hook.run();
      for (var pipeline : pipelineSnapshot) pipeline.ownerClosed();
      for (var frontend : frontends) frontend.ownerClosed();
      frontends.clear();
      if (w != null) w.close();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(11);
      for (var gate : List.copyOf(inFlightPipelineStarts)) {
        gate.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      }
      // Include any pipeline registered just before its startGate finished.
      for (var pipeline : List.copyOf(activePipelines)) {
        pipelineSnapshot.add(pipeline);
        pipeline.ownerClosed();
      }
      if (processKernel != null) {
        for (long pid : children.keySet()) {
          if (!table.inspect(pid).state().terminal()) processKernel.stopOwnedChild(caller, pid);
        }
      }
      String pipelineCleanupFailure = null;
      for (var pipeline : pipelineSnapshot) {
        var res = pipeline.completionFuture().get(
            Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        if ("CLEANUP_FAILED".equals(res.error()) && pipelineCleanupFailure == null) {
          pipelineCleanupFailure = res.message();
        }
      }
      List<Long> unconfirmedChildren = new ArrayList<>();
      Throwable firstChildFailure = null;
      if (processKernel != null) {
        for (var entry : children.entrySet()) {
          try {
            entry.getValue().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
          } catch (ExecutionException | TimeoutException childFail) {
            unconfirmedChildren.add(entry.getKey());
            if (firstChildFailure == null) {
              firstChildFailure = childFail.getCause() == null ? childFail : childFail.getCause();
            }
          }
        }
      }
      processEndpoints.clear();
      pythonProcesses.clear();
      activePipelineStopHooks.clear();
      activePipelines.clear();
      if (pipelineCleanupFailure != null || !unconfirmedChildren.isEmpty()) {
        String message = pipelineCleanupFailure != null
            ? "CLEANUP_FAILED: " + pipelineCleanupFailure
            : "CLEANUP_FAILED: Unconfirmed child cleanup for PIDs " + unconfirmedChildren;
        if (pipelineCleanupFailure != null && !unconfirmedChildren.isEmpty()) {
          message += " (unconfirmed child PIDs " + unconfirmedChildren + ")";
        }
        var failure = new KernelException(ErrorCode.TIMEOUT, message, firstChildFailure);
        ownedCleanup.completeExceptionally(failure);
        throw failure;
      }
      ownedCleanup.complete(null);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      var failure = new KernelException(ErrorCode.SOURCE_CLOSED, "Owned child cleanup interrupted", interrupted);
      ownedCleanup.completeExceptionally(failure); throw failure;
    } catch (ExecutionException | TimeoutException failed) {
      var failure = new KernelException(ErrorCode.TIMEOUT, "Owned child cleanup unconfirmed", failed);
      ownedCleanup.completeExceptionally(failure); throw failure;
    } catch (RuntimeException | Error failed) {
      ownedCleanup.completeExceptionally(failed); throw failed;
    }
  }

  private static LaunchRequest snapshot(Value value) {
    String id = value.getMember("runtimeId").asString(), cwd = value.getMember("cwd").asString();
    List<String> argv = strings(value.getMember("argv")),
        keys = strings(value.getMember("environmentKeys")),
        values = strings(value.getMember("environmentValues"));
    if (keys.size() != values.size()) {
      throw new IllegalArgumentException("CONFIG_ERROR: environment lengths differ");
    }
    Map<String, String> env = new LinkedHashMap<>();
    for (int i = 0; i < keys.size(); i++) {
      if (env.put(keys.get(i), values.get(i)) != null) {
        throw new IllegalArgumentException("CONFIG_ERROR: duplicate environment key");
      }
    }
    Path stdoutPath = outputPath(value, "stdoutPath"), stderrPath = outputPath(value, "stderrPath");
    boolean stdoutAppend = outputAppend(value, "stdoutAppend"),
        stderrAppend = outputAppend(value, "stderrAppend");
    if (stdoutAppend && stdoutPath == null || stderrAppend && stderrPath == null)
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Append requires an output path");
    return new LaunchRequest(
        id,
        argv,
        Path.of(cwd),
        env,
        strings(value.getMember("classpath")).stream().map(Path::of).toList(),
        stdoutPath, stdoutAppend, stderrPath, stderrAppend);
  }

  private static Path outputPath(Value value, String name) {
    if (!value.hasMember(name)) return null; // Original six-field projections remain valid.
    Value path = value.getMember(name);
    if (path == null || path.isNull()) return null;
    if (!path.isString() || path.asString().isEmpty())
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid output path: " + name);
    try {
      Path result = Path.of(path.asString());
      if (!result.isAbsolute()) throw new IllegalArgumentException("Expected absolute path");
      return result;
    } catch (IllegalArgumentException invalid) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid output path: " + name, invalid);
    }
  }

  private static boolean outputAppend(Value value, String name) {
    if (!value.hasMember(name)) return false;
    Value append = value.getMember(name);
    if (append == null || !append.isBoolean())
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected boolean: " + name);
    return append.asBoolean();
  }

  private static void rejectLifecycleRedirection(LaunchRequest request) {
    if (!request.redirectsOutput()) return;
    String entry = request.argv().get(0);
    int colon = entry.indexOf(':');
    if (colon > 0 && Set.of("init", "esh", "tsh", "shutdown").contains(entry.substring(colon + 1)))
      throw new KernelException(ErrorCode.CONFIG_ERROR,
          "Output redirection is not supported for lifecycle targets");
  }

  private static List<String> strings(Value value) {
    if (value == null || !value.hasArrayElements()) {
      throw new IllegalArgumentException("CONFIG_ERROR: expected string array");
    }
    int size = Math.toIntExact(value.getArraySize());
    List<String> result = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      result.add(value.getArrayElement(i).asString());
    }
    return List.copyOf(result);
  }

  private static ProxyObject outcome(ProcessOutcome result) {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("state", result.state().name());
    values.put("exitCode", result.exitCode());
    values.put("error", result.error() == null ? "" : result.error().name());
    values.put("message", result.message());
    return immutable(values);
  }

  private static ProxyObject immutable(Map<String, Object> values) {
    return new ProxyObject() {
      public Object getMember(String key) {
        return values.get(key);
      }

      public Object getMemberKeys() {
        return values.keySet().toArray(String[]::new);
      }

      public boolean hasMember(String key) {
        return values.containsKey(key);
      }

      public void putMember(String key, Value v) {
        throw denied("Projection is immutable");
      }
    };
  }
}
