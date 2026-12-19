package org.espressh.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.espressh.core.BytePipe;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessOutcome;
import org.espressh.core.ProcessRecord;
import org.espressh.core.ProcessState;
import org.espressh.core.ProcessTable;
import org.espressh.core.RuntimeProfile;
import org.espressh.core.VirtualTerminalService;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

/**
 * Host-coordinated multi-stage JVP pipeline using bounded 64 KiB {@link BytePipe} channels,
 * single-pipeline VTS foreground/interrupt ownership, shared atomic capture budgeting, and
 * confirmed cleanup across all stages (v0.2 M1).
 */
final class ManagedPipeline {
  static final int PIPE_CAPACITY = 65_536;
  static final int DEFAULT_MAX_CAPTURE_BYTES = 16 * 1024 * 1024;
  static final int MAX_CAPTURE_BYTES_LIMIT = 64 * 1024 * 1024;
  private static final long CANCEL_CLEANUP_TIMEOUT_SECONDS = 10L;

  enum StreamMode {
    INHERIT,
    CAPTURE,
    NULL;

    static StreamMode parse(String value, StreamMode fallback) {
      if (value == null) return fallback;
      return switch (value) {
        case "inherit" -> INHERIT;
        case "capture" -> CAPTURE;
        case "null" -> NULL;
        default -> throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Unsupported pipeline stream mode: " + value);
      };
    }
  }

  record Spec(
      List<LaunchRequest> stages,
      byte[] stdinBytes,
      StreamMode stdoutMode,
      StreamMode stderrMode,
      int maxCaptureBytes,
      boolean foreground) {
    Spec {
      if (stages == null || stages.isEmpty()) {
        throw new KernelException(ErrorCode.CONFIG_ERROR, "Pipeline requires at least one stage");
      }
      stages = List.copyOf(stages);
      stdinBytes = stdinBytes == null ? null : stdinBytes.clone();
      stdoutMode = Objects.requireNonNull(stdoutMode);
      stderrMode = Objects.requireNonNull(stderrMode);
      if (maxCaptureBytes < 0 || maxCaptureBytes > MAX_CAPTURE_BYTES_LIMIT) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR,
            "maxCaptureBytes must be between 0 and " + MAX_CAPTURE_BYTES_LIMIT);
      }
    }
  }

  record PreparedStage(
      LaunchRequest request,
      RuntimeProfile profile,
      JvpRuntime.Launch launch,
      boolean tboxReadOnly,
      boolean python,
      boolean tshScript) {}

  record Result(
      int exitCode,
      int[] stageCodes,
      String[] stageStates,
      byte[] stdout,
      byte[] stderr,
      int[] stderrLengths,
      boolean cancelled,
      String error,
      String message) {

    ProxyObject toProxy() {
      List<Object> codes = new ArrayList<>(stageCodes.length);
      for (int c : stageCodes) codes.add(c);
      List<Object> states = new ArrayList<>(stageStates.length);
      for (String s : stageStates) states.add(s);
      List<Object> errLens = new ArrayList<>(stderrLengths.length);
      for (int l : stderrLengths) errLens.add(l);
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("exitCode", exitCode);
      map.put("stageCodes", ProxyArray.fromList(codes));
      map.put("stageStates", ProxyArray.fromList(states));
      map.put("stdout", byteArrayProxy(stdout));
      map.put("stderr", byteArrayProxy(stderr));
      map.put("stderrLengths", ProxyArray.fromList(errLens));
      map.put("cancelled", cancelled);
      map.put("error", error);
      map.put("message", message);
      return ProxyObject.fromMap(map);
    }
  }

  @FunctionalInterface
  interface StageStarter {
    RuntimeProvider.Execution start(
        int index,
        ProcessRecord record,
        PreparedStage stage,
        ProcessIo io,
        JvkProcessApi childApi);
  }

  private final JvkProcessApi owner;
  private final JVK kernel;
  private final VirtualTerminalService vts;
  private final long terminal;
  private final boolean foreground;
  private final long foregroundPid;
  private final long[] pids;
  private final ProcessRecord[] records;
  private final List<CompletableFuture<Void>> cleanups;
  private final BytePipe[] interPipes;
  private final BytePipe stdinPipe;
  private final Thread stdinThread;
  private final BudgetedCaptureStream stdoutCapture;
  private final BudgetedCaptureStream[] stderrCaptures;
  // One signal from foreground acquisition through confirmed cleanup. The first cause wins.
  private enum Reason { CANCEL, OWNER_CLOSED, LIMIT, START_FAILED, CLEANUP_FAILED }
  record Stop(Reason reason, int stage, long deadline) {
    Stop(Reason reason, int stage) {
      this(reason, stage, System.nanoTime() + TimeUnit.SECONDS.toNanos(CANCEL_CLEANUP_TIMEOUT_SECONDS));
    }
  }

  static CompletableFuture<Stop> newStopSignal() {
    return new CompletableFuture<>();
  }

  static void signalOwnerClosed(CompletableFuture<Stop> stop) {
    stop.complete(new Stop(Reason.OWNER_CLOSED, -1));
  }

  private final CompletableFuture<Stop> stop;
  private final AtomicBoolean foregroundReleased = new AtomicBoolean();
  private final AtomicBoolean finalized = new AtomicBoolean();
  private final Runnable cancelAction;
  private final Runnable unregisterOwnerHook;
  private final CompletableFuture<Result> resultFuture = new CompletableFuture<>();

  private ManagedPipeline(
      JvkProcessApi owner,
      JVK kernel,
      VirtualTerminalService vts,
      long terminal,
      boolean foreground,
      long foregroundPid,
      long[] pids,
      ProcessRecord[] records,
      List<CompletableFuture<Void>> cleanups,
      BytePipe[] interPipes,
      BytePipe stdinPipe,
      Thread stdinThread,
      BudgetedCaptureStream stdoutCapture,
      BudgetedCaptureStream[] stderrCaptures,
      CompletableFuture<Stop> stop,
      Runnable cancelAction,
      Runnable unregisterOwnerHook) {
    this.owner = owner;
    this.kernel = kernel;
    this.vts = vts;
    this.terminal = terminal;
    this.foreground = foreground;
    this.foregroundPid = foregroundPid;
    this.pids = pids;
    this.records = records;
    this.interPipes = interPipes;
    this.stdinPipe = stdinPipe;
    this.stdinThread = stdinThread;
    this.stdoutCapture = stdoutCapture;
    this.stderrCaptures = stderrCaptures;
    this.stop = stop;
    this.cancelAction = cancelAction;
    this.unregisterOwnerHook = unregisterOwnerHook;
    this.cleanups = List.copyOf(cleanups);
    // Ready notifications can run under an execution lock. Only enqueue control work there.
    stop.thenAccept(request -> {
      if (request != null) {
        kernel.dispatchPipelineStop(() -> {
          stopStages(request);
          triggerFinalize();
        });
      }
    });
    // Host-driven completion: finalize and clean up even when no JS waiter calls waitResult/awaitCompletion.
    CompletableFuture.allOf(this.cleanups.toArray(CompletableFuture[]::new))
        .whenComplete((unused, ignored) -> triggerFinalize());
  }

  private static CompletableFuture<Void> watch(
      int index, RuntimeProvider.Execution execution, CompletableFuture<Stop> stop) {
    ProcessRecord record = execution.process();
    var ready = execution.readyCompletion();
    ready.whenComplete((unused, failure) -> {
      if (failure == null) return;
      // A stop before entry also rejects ready, but goes through STOPPING / CANCELLED.
      ProcessState state = record.state();
      if (state == ProcessState.STARTING || state == ProcessState.FAILED) {
        stop.complete(new Stop(Reason.START_FAILED, index));
      }
    });
    return execution.cleanupCompletion().whenComplete((unused, failure) -> {
      if (failure != null) {
        stop.complete(new Stop(Reason.CLEANUP_FAILED, index));
        return;
      }
      // Some launchers (notably WASI) resolve their entry after Context creation.
      ProcessOutcome outcome = record.outcome().orElseThrow();
      if (outcome.state() == ProcessState.FAILED
          && (ready.isCompletedExceptionally() || outcome.error() == ErrorCode.ENTRY_NOT_FOUND)) {
        stop.complete(new Stop(Reason.START_FAILED, index));
      }
    });
  }

  static ManagedPipeline start(
      JvkProcessApi owner,
      JVK kernel,
      VirtualTerminalService vts,
      long caller,
      long terminal,
      ProcessIo inheritedIo,
      Spec spec,
      List<PreparedStage> preparedStages,
      ProcessTable table,
      CompletableFuture<Stop> stop,
      Runnable unregisterOwnerHook,
      java.util.function.BiFunction<Integer, Long, JvkProcessApi> createChildApi,
      StageStarter stageStarter) {
    int n = preparedStages.size();
    BytePipe[] interPipes = new BytePipe[Math.max(0, n - 1)];
    for (int i = 0; i < interPipes.length; i++) {
      interPipes[i] = new BytePipe(PIPE_CAPACITY);
    }
    BytePipe stdinPipe = spec.stdinBytes() != null ? new BytePipe(PIPE_CAPACITY) : null;
    AtomicInteger remainingBudget = new AtomicInteger(spec.maxCaptureBytes());
    Runnable triggerCancel = () -> stop.complete(new Stop(Reason.CANCEL, -1));
    Runnable onBudgetExceeded = () -> stop.complete(new Stop(Reason.LIMIT, -1));

    long[] pids = new long[n];
    ProcessRecord[] records = new ProcessRecord[n];
    List<CompletableFuture<Void>> cleanups = new ArrayList<>(n);

    LaunchRequest lastRequest = preparedStages.get(n - 1).request();
    BudgetedCaptureStream stdoutCapture =
        (spec.stdoutMode() == StreamMode.CAPTURE && lastRequest.stdoutPath() == null)
            ? new BudgetedCaptureStream(remainingBudget, onBudgetExceeded)
            : null;
    BudgetedCaptureStream[] stderrCaptures = new BudgetedCaptureStream[n];
    if (spec.stderrMode() == StreamMode.CAPTURE) {
      for (int i = 0; i < n; i++) {
        boolean lastFileErr = (i == n - 1 && lastRequest.stderrPath() != null);
        if (!lastFileErr) {
          stderrCaptures[i] = new BudgetedCaptureStream(remainingBudget, onBudgetExceeded);
        }
      }
    }

    boolean foregroundAcquired = false;
    long fgPid = -1L;
    ProcessIo vtIo = null;
    Thread stdinThread = null;
    int startedCount = 0;

    try {
      // Keep PID allocation and execution registration atomic with shutdown. Rollback
      // must release the table lock before waiting for a child that can itself use it.
      synchronized (table) {
        for (int i = 0; i < n; i++) {
          if (stop.isDone()) break;
          if (owner.isClosing()) {
            throw new KernelException(ErrorCode.SOURCE_CLOSED, "Pipeline cancelled during startup");
          }
          PreparedStage stage = preparedStages.get(i);
          ProcessRecord record = table.spawn(caller, stage.request());
          records[i] = record;
          pids[i] = record.pid();

          if (i == 0 && spec.foreground()) {
            fgPid = record.pid();
            kernel.registerPipelineInterrupt(fgPid, triggerCancel);
            vts.pushForegroundFromShell(terminal, caller, fgPid);
            foregroundAcquired = true;
            vtIo = vts.processIo(terminal, fgPid);
          }

          OutputStream inheritedOut = vtIo != null ? vtIo.out() : inheritedIo.out();
          OutputStream inheritedErr = vtIo != null ? vtIo.err() : inheritedIo.err();

          InputStream stageIn;
          if (i > 0) {
            stageIn = interPipes[i - 1].input();
          } else if (stdinPipe != null) {
            stageIn = stdinPipe.input();
          } else if (vtIo != null) {
            stageIn = vtIo.in();
          } else {
            stageIn = InputStream.nullInputStream();
          }

          OutputStream stageOut;
          if (i < n - 1) {
            stageOut = interPipes[i].output();
          } else if (stage.request().stdoutPath() != null) {
            stageOut = OutputStream.nullOutputStream();
          } else if (stdoutCapture != null) {
            stageOut = stdoutCapture;
          } else if (spec.stdoutMode() == StreamMode.NULL) {
            stageOut = OutputStream.nullOutputStream();
          } else {
            stageOut = ProcessIo.borrowOutput(inheritedOut);
          }

          OutputStream stageErr;
          if (i == n - 1 && stage.request().stderrPath() != null) {
            stageErr = OutputStream.nullOutputStream();
          } else if (stderrCaptures[i] != null) {
            stageErr = stderrCaptures[i];
          } else if (spec.stderrMode() == StreamMode.NULL) {
            stageErr = OutputStream.nullOutputStream();
          } else {
            stageErr = ProcessIo.borrowOutput(inheritedErr);
          }

          ProcessIo stageIo = new ProcessIo(stageIn, stageOut, stageErr);
          JvkProcessApi childApi = createChildApi.apply(i, record.pid());
          RuntimeProvider.Execution exec = stageStarter.start(i, record, stage, stageIo, childApi);
          cleanups.add(watch(i, exec, stop));
          startedCount = i + 1;

          if (i == 0 && stdinPipe != null) {
            byte[] data = spec.stdinBytes();
            stdinThread = startStdinFeeder(stdinPipe, data);
          }
        }
      }
      if (startedCount == 0) {
        throw new KernelException(ErrorCode.SOURCE_CLOSED, "Pipeline cancelled during startup");
      }
      // Cancellation or an asynchronous failure can arrive between two dispatches.
      // Only started stages have PIDs and outcomes.
      if (startedCount < n) {
        pids = Arrays.copyOf(pids, startedCount);
        records = Arrays.copyOf(records, startedCount);
        stderrCaptures = Arrays.copyOf(stderrCaptures, startedCount);
      }
      return new ManagedPipeline(
          owner, kernel, vts, terminal, foregroundAcquired, fgPid, pids, records, cleanups,
          interPipes, stdinPipe, stdinThread, stdoutCapture, stderrCaptures, stop, triggerCancel,
          unregisterOwnerHook);
    } catch (RuntimeException | Error failure) {
      if (unregisterOwnerHook != null) unregisterOwnerHook.run();
      // Partial startup rollback: close all pipes, stop every already-started stage, confirm cleanup.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CANCEL_CLEANUP_TIMEOUT_SECONDS);
      closeAllPipes(interPipes, stdinPipe);
      if (stdinThread != null) {
        stdinThread.interrupt();
      }
      for (int j = 0; j < startedCount; j++) {
        try {
          owner.stopOwnedStage(records[j].pid());
        } catch (RuntimeException ignored) {
          // Stage may already be terminal.
        }
      }
      List<Long> unconfirmed = new ArrayList<>();
      for (int j = 0; j < startedCount; j++) {
        try {
          cleanups.get(j).get(
              Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          unconfirmed.add(records[j].pid());
        } catch (ExecutionException | TimeoutException cleanupFail) {
          unconfirmed.add(records[j].pid());
          failure.addSuppressed(cleanupFail);
        }
      }
      if (stdinThread != null) {
        try {
          long remaining = deadline - System.nanoTime();
          if (remaining > 0) TimeUnit.NANOSECONDS.timedJoin(stdinThread, remaining);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
      // Confirm any spawned-but-not-started ProcessRecord so ProcessTable never retains a NEW entry.
      for (int j = startedCount; j < n; j++) {
        if (records[j] != null && !records[j].state().terminal()) {
          records[j].requestStop();
          records[j].confirm(
              ProcessOutcome.failed(ErrorCode.START_FAILED, "Pipeline startup aborted"));
        }
      }
      if (fgPid > 0) kernel.unregisterPipelineInterrupt(fgPid, triggerCancel);
      if (foregroundAcquired) {
        try {
          vts.releaseProcessIo(terminal, fgPid);
          if (vts.foreground(terminal) == fgPid) {
            vts.foregroundCompleted(terminal, fgPid);
          }
        } catch (RuntimeException restoreFail) {
          if (!(restoreFail instanceof KernelException k
              && k.code() == ErrorCode.RESOURCE_CLOSED)) {
            failure.addSuppressed(restoreFail);
          }
        }
      }
      if (stdinThread != null && stdinThread.isAlive()) {
        failure.addSuppressed(new TimeoutException("Pipeline stdin feeder did not stop"));
      }
      if (!unconfirmed.isEmpty()) {
        throw new KernelException(
            ErrorCode.START_FAILED,
            "Pipeline partial startup rollback left unconfirmed PIDs " + unconfirmed,
            failure);
      }
      throw failure;
    }
  }

  private static Thread startStdinFeeder(BytePipe stdinPipe, byte[] data) {
    Thread feeder =
        new Thread(
            () -> {
              try (OutputStream out = stdinPipe.output()) {
                int off = 0;
                while (off < data.length) {
                  int chunk = Math.min(8192, data.length - off);
                  out.write(data, off, chunk);
                  off += chunk;
                }
                out.flush();
              } catch (IOException ignored) {
                // Reader exited early or pipe cancelled.
              }
            },
            "jvk-pipe-stdin");
    feeder.setDaemon(true);
    feeder.start();
    return feeder;
  }

  private static void closeAllPipes(BytePipe[] interPipes, BytePipe stdinPipe) {
    if (stdinPipe != null) stdinPipe.close();
    for (BytePipe pipe : interPipes) {
      if (pipe != null) pipe.close();
    }
  }

  long[] pids() {
    return pids.clone();
  }

  void ownerClosed() {
    stop.complete(new Stop(Reason.OWNER_CLOSED, -1));
  }

  /** Idempotent, non-blocking cancellation of all surviving stages and pipe endpoints. */
  void cancel() {
    cancelAction.run();
  }

  private void stopStages(Stop request) {
    closeAllPipes(interPipes, stdinPipe);
    if (stdinThread != null) {
      stdinThread.interrupt();
    }
    if (foreground && foregroundPid > 0) {
      try {
        vts.releaseProcessIo(terminal, foregroundPid);
      } catch (RuntimeException ignored) {
        // Terminal may already be closed.
      }
    }
    for (int i = 0; i < records.length; i++) {
      // Preserve the failing stage's own diagnosis while stopping its peers.
      if (i == request.stage()) continue;
      ProcessRecord rec = records[i];
      if (rec != null && !rec.state().terminal()) {
        try {
          owner.stopOwnedStage(rec.pid());
        } catch (RuntimeException ignored) {
          // Owner closing or stage already terminal.
        }
      }
    }
  }

  private void triggerFinalize() {
    if (!finalized.compareAndSet(false, true)) return;
    boolean allDone = cleanups.stream().allMatch(CompletableFuture::isDone)
        && (stdinThread == null || !stdinThread.isAlive());
    if (allDone) {
      completeResultFuture();
    } else {
      Thread finisher = new Thread(this::completeResultFuture, "jvk-pipe-finalize");
      finisher.setDaemon(true);
      finisher.start();
    }
  }

  private void completeResultFuture() {
    try {
      Result result = awaitCleanup();
      resultFuture.complete(result);
    } catch (RuntimeException | Error failure) {
      resultFuture.completeExceptionally(failure);
    }
  }

  CompletableFuture<Result> completionFuture() {
    return resultFuture.copy();
  }

  boolean isFinished() {
    return resultFuture.isDone();
  }

  /** Synchronous completion wait for interactive shell and Host contract tests. */
  Result waitResult() {
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return resultFuture.get();
        } catch (InterruptedException interrupt) {
          interrupted = true;
          cancel();
        } catch (ExecutionException failure) {
          if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
          if (failure.getCause() instanceof Error error) throw error;
          throw new RuntimeException(failure.getCause());
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  void awaitCompletion(
      org.graalvm.polyglot.Value callback, org.espressh.runtime.nodelibs.NodeHostLoop loop) {
    if (loop == null) {
      throw new KernelException(
          ErrorCode.ACCESS_DENIED, "awaitCompletion requires script event loop");
    }
    if (callback == null || !callback.canExecute()) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "awaitCompletion requires a callback function");
    }
    AtomicBoolean delivered = new AtomicBoolean();
    resultFuture.whenComplete(
        (result, failure) -> {
          if (!delivered.compareAndSet(false, true)) return;
          if (loop.isClosing() || loop.exitRequested()) return;
          loop.enqueue(
              () -> {
                if (loop.isClosing() || loop.exitRequested()) return;
                if (failure != null) {
                  Result errResult =
                      new Result(
                          1,
                          new int[0],
                          new String[0],
                          new byte[0],
                          new byte[0],
                          new int[0],
                          false,
                          "CLEANUP_FAILED",
                          failure.getMessage());
                  callback.executeVoid(errResult.toProxy());
                } else {
                  callback.executeVoid(result.toProxy());
                }
              });
        });
  }

  private Result awaitCleanup() {
    List<Long> unconfirmed = new ArrayList<>();
    Throwable firstCleanupFailure = null;
    boolean interrupted = false;
    boolean feederStuck = false;
    try {
      for (int i = 0; i < cleanups.size(); i++) {
        CompletableFuture<Void> cleanup = cleanups.get(i);
        try {
          // A live job has no runtime limit. A later cancellation wakes this same wait.
          if (!cleanup.isDone() && !stop.isDone()) CompletableFuture.anyOf(cleanup, stop).get();
          Stop request = stop.getNow(null);
          if (request == null) cleanup.get();
          else cleanup.get(Math.max(0, request.deadline() - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupt) {
          interrupted = true;
          cancel();
          i--; // Retry under the cancellation deadline before reporting an unconfirmed PID.
        } catch (ExecutionException | TimeoutException failure) {
          unconfirmed.add(pids[i]);
          if (firstCleanupFailure == null) {
            firstCleanupFailure = failure.getCause() == null ? failure : failure.getCause();
          }
        }
      }
      if (stdinThread != null) {
        Stop request = stop.getNow(null);
        long remaining = request == null ? TimeUnit.SECONDS.toNanos(CANCEL_CLEANUP_TIMEOUT_SECONDS)
            : request.deadline() - System.nanoTime();
        try {
          if (remaining > 0) TimeUnit.NANOSECONDS.timedJoin(stdinThread, remaining);
        } catch (InterruptedException interrupt) {
          interrupted = true;
          cancel();
        }
        feederStuck = stdinThread.isAlive();
      }
    } finally {
      stop.complete(null); // Ignore stale Ctrl-C callbacks after the job has finished.
      if (interrupted) Thread.currentThread().interrupt();
      try {
        releaseForegroundOnce();
      } finally {
        if (unregisterOwnerHook != null) unregisterOwnerHook.run();
        owner.pipelineFinished(this);
      }
    }

    int n = records.length;
    int[] stageCodes = new int[n];
    String[] stageStates = new String[n];
    for (int i = 0; i < n; i++) {
      ProcessRecord rec = records[i];
      stageStates[i] = rec.state().name();
      stageCodes[i] = rec.outcome().map(ProcessOutcome::exitCode).orElse(1);
    }

    byte[] stdoutBytes = stdoutCapture != null ? stdoutCapture.toByteArray() : new byte[0];
    int[] stderrLengths = new int[n];
    ByteArrayOutputStream combinedStderr = new ByteArrayOutputStream();
    for (int i = 0; i < n; i++) {
      if (stderrCaptures[i] != null) {
        byte[] part = stderrCaptures[i].toByteArray();
        stderrLengths[i] = part.length;
        combinedStderr.write(part, 0, part.length);
      } else {
        stderrLengths[i] = 0;
      }
    }
    byte[] stderrBytes = combinedStderr.toByteArray();

    Stop request = stop.join();
    Reason reason = request == null ? null : request.reason();
    boolean wasCancelled = reason == Reason.CANCEL || reason == Reason.OWNER_CLOSED || reason == Reason.LIMIT;
    String error = null;
    String message = null;
    int exitCode;

    if (!unconfirmed.isEmpty() || feederStuck) {
      error = "CLEANUP_FAILED";
      message = "Unconfirmed pipeline cleanup for PIDs " + unconfirmed
          + (feederStuck ? " (stdin feeder still running)" : "");
      if (reason == Reason.LIMIT) message += " (after RESOURCE_LIMIT)";
      if (reason == Reason.START_FAILED) message += " (after START_FAILED at PID " + pids[request.stage()] + ")";
      if (firstCleanupFailure != null && firstCleanupFailure.getMessage() != null)
        message += ": " + firstCleanupFailure.getMessage();
      exitCode = 1;
    } else if (reason == Reason.LIMIT) {
      error = ErrorCode.RESOURCE_LIMIT.name();
      message = "Pipeline capture exceeded maxCaptureBytes limit";
      exitCode = 1;
    } else if (reason == Reason.START_FAILED) {
      error = ErrorCode.START_FAILED.name();
      ProcessRecord failed = records[request.stage()];
      message = "Stage " + request.stage() + " (PID " + failed.pid() + "): "
          + failed.outcome().orElseThrow().message();
      exitCode = 1;
    } else if (reason == Reason.OWNER_CLOSED) {
      error = ErrorCode.SOURCE_CLOSED.name();
      message = "SOURCE_CLOSED: caller stopped";
      exitCode = 130;
    } else {
      exitCode = wasCancelled ? 130 : stageCodes[n - 1];
    }

    return new Result(
            exitCode,
            stageCodes,
            stageStates,
            stdoutBytes,
            stderrBytes,
            stderrLengths,
            wasCancelled,
            error,
            message);
  }

  /** Helper exposing structural Broken Pipe state of inter-stage pipes for diagnostics/tests. */
  boolean isInterPipeBrokenPipe(int index) {
    if (index < 0 || index >= interPipes.length) return false;
    return interPipes[index].readerClosed() && !interPipes[index].cancelled();
  }

  private void releaseForegroundOnce() {
    if (!foreground || !foregroundReleased.compareAndSet(false, true)) {
      return;
    }
    kernel.unregisterPipelineInterrupt(foregroundPid, cancelAction);
    try {
      vts.releaseProcessIo(terminal, foregroundPid);
      if (vts.foreground(terminal) == foregroundPid) {
        vts.foregroundCompleted(terminal, foregroundPid);
      }
    } catch (KernelException gone) {
      if (gone.code() != ErrorCode.RESOURCE_CLOSED) {
        throw gone;
      }
    }
  }

  ProxyObject handle() {
    return handle(true, null);
  }

  ProxyObject handle(boolean allowSyncWait, org.espressh.runtime.nodelibs.NodeHostLoop scriptLoop) {
    Map<String, Object> members = new LinkedHashMap<>();
    members.put(
        "pids",
        (ProxyExecutable)
            args -> {
              List<Object> list = new ArrayList<>(pids.length);
              for (long pid : pids) list.add(pid);
              return ProxyArray.fromList(list);
            });
    if (allowSyncWait) {
      members.put("waitResult", (ProxyExecutable) args -> waitResult().toProxy());
    } else {
      members.put(
          "waitResult",
          (ProxyExecutable)
              args -> {
                throw new KernelException(
                    ErrorCode.ACCESS_DENIED,
                    "Script thread must not block on waitResult(); use awaitCompletion()");
              });
    }
    if (scriptLoop != null) {
      members.put(
          "awaitCompletion",
          (ProxyExecutable)
              args -> {
                if (args.length != 1) {
                  throw new KernelException(
                      ErrorCode.CONFIG_ERROR, "awaitCompletion requires one callback argument");
                }
                awaitCompletion(args[0], scriptLoop);
                return null;
              });
    }
    members.put(
        "cancel",
        (ProxyExecutable)
            args -> {
              cancel();
              return null;
            });
    return ProxyObject.fromMap(members);
  }

  private static ProxyArray byteArrayProxy(byte[] data) {
    return new ProxyArray() {
      @Override
      public Object get(long index) {
        return data[Math.toIntExact(index)] & 0xff;
      }

      @Override
      public void set(long index, org.graalvm.polyglot.Value value) {
        throw new KernelException(ErrorCode.ACCESS_DENIED, "ACCESS_DENIED: Result buffer is immutable");
      }

      @Override
      public long getSize() {
        return data.length;
      }
    };
  }

  /** Per-source synchronized capture stream backed by a shared atomic remaining-byte budget. */
  static final class BudgetedCaptureStream extends OutputStream {
    private final AtomicInteger remainingBudget;
    private final Runnable onExceeded;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private boolean closed;

    BudgetedCaptureStream(AtomicInteger remainingBudget, Runnable onExceeded) {
      this.remainingBudget = remainingBudget;
      this.onExceeded = onExceeded;
    }

    @Override
    public void write(int b) throws IOException {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (closed) throw new IOException("RESOURCE_CLOSED");
      if (len == 0) return;
      while (true) {
        int available = remainingBudget.get();
        if (len > available) {
          closed = true;
          onExceeded.run();
          throw new IOException("RESOURCE_LIMIT");
        }
        if (remainingBudget.compareAndSet(available, available - len)) {
          break;
        }
      }
      buffer.write(b, off, len);
    }

    @Override
    public synchronized void close() {
      closed = true;
    }

    synchronized byte[] toByteArray() {
      return buffer.toByteArray();
    }
  }
}
