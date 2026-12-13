package org.espressh.runtime.nodelibs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.espressh.core.ProcessIo;

/**
 * Single-threaded event loop owned by one JVP Context ({@code libnodecore}). Background timers and
 * I/O readers never touch the polyglot Context directly; they enqueue tasks drained exclusively on
 * the JVP's owner thread.
 */
public final class NodeHostLoop implements AutoCloseable {
  private static final Runnable WAKEUP = () -> {};

  private final Path cwd;
  private final Map<String, String> env;
  private final ProcessIo io;
  private final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
  private final AtomicInteger activeRefs = new AtomicInteger();
  private final AtomicBoolean closing = new AtomicBoolean();
  private final AtomicBoolean exitRequested = new AtomicBoolean();
  private volatile int exitCode;
  private final AtomicLong nextTimerId = new AtomicLong(1);
  private final Map<Long, TimerEntry> timers = new ConcurrentHashMap<>();
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "jvp-nodeloop-timer");
            t.setDaemon(true);
            return t;
          });

  private final Object stdinLock = new Object();
  private Thread stdinThread;
  private volatile boolean stdinActive;
  private boolean stdinStarted;

  private record TimerEntry(
      long id, boolean repeat, ScheduledFuture<?> future, AtomicBoolean alive) {}

  public NodeHostLoop(Path cwd, Map<String, String> env, ProcessIo io) {
    this.cwd = Objects.requireNonNull(cwd);
    this.env = Map.copyOf(Objects.requireNonNull(env));
    this.io = Objects.requireNonNull(io);
  }

  public Path cwd() {
    return cwd;
  }

  public Map<String, String> env() {
    return env;
  }

  public ProcessIo io() {
    return io;
  }

  public boolean isClosing() {
    return closing.get();
  }

  public void ref() {
    activeRefs.incrementAndGet();
  }

  public void unref() {
    if (activeRefs.decrementAndGet() <= 0) {
      queue.offer(WAKEUP);
    }
  }

  public void enqueue(Runnable task) {
    Objects.requireNonNull(task);
    if (closing.get() || exitRequested.get()) return;
    queue.offer(task);
  }

  public void requestExit(int code) {
    exitCode = code;
    exitRequested.set(true);
    queue.offer(WAKEUP);
  }

  public boolean exitRequested() {
    return exitRequested.get();
  }

  public int exitCode() {
    return exitCode;
  }

  public long scheduleTimer(long delayMs, boolean repeat, Runnable callback) {
    Objects.requireNonNull(callback);
    if (closing.get() || exitRequested.get()) return -1L;
    long delay = Math.max(0L, delayMs);
    long id = nextTimerId.getAndIncrement();
    AtomicBoolean alive = new AtomicBoolean(true);
    ref();
    Runnable fire =
        () -> {
          if (closing.get() || exitRequested.get() || !alive.get()) return;
          if (!repeat) {
            if (!alive.compareAndSet(true, false)) return;
            timers.remove(id);
            enqueue(
                () -> {
                  try {
                    if (!closing.get() && !exitRequested.get()) callback.run();
                  } finally {
                    unref();
                  }
                });
          } else {
            enqueue(
                () -> {
                  if (!closing.get() && !exitRequested.get() && alive.get()) {
                    callback.run();
                  }
                });
          }
        };
    ScheduledFuture<?> future =
        repeat
            ? scheduler.scheduleAtFixedRate(fire, Math.max(1L, delay), Math.max(1L, delay), TimeUnit.MILLISECONDS)
            : scheduler.schedule(fire, delay, TimeUnit.MILLISECONDS);
    timers.put(id, new TimerEntry(id, repeat, future, alive));
    return id;
  }

  public void clearTimer(long id) {
    TimerEntry entry = timers.remove(id);
    if (entry != null && entry.alive().compareAndSet(true, false)) {
      entry.future().cancel(false);
      unref();
    }
  }

  public void startStdin(Consumer<String> onData, Runnable onEnd) {
    Objects.requireNonNull(onData);
    Objects.requireNonNull(onEnd);
    synchronized (stdinLock) {
      if (closing.get() || exitRequested.get()) return;
      if (stdinActive) return;
      stdinActive = true;
      ref();
      if (stdinStarted) return;
      stdinStarted = true;
      InputStream in = io.in();
      Thread reader =
          new Thread(
              () -> {
                byte[] buf = new byte[256];
                try {
                  while (!closing.get() && !exitRequested.get()) {
                    int n = in.read(buf);
                    if (n < 0) {
                      enqueue(
                          () -> {
                            stopStdinRef();
                            if (!closing.get() && !exitRequested.get()) onEnd.run();
                          });
                      break;
                    }
                    if (n > 0 && stdinActive) {
                      String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                      enqueue(
                          () -> {
                            if (stdinActive && !closing.get() && !exitRequested.get()) {
                              onData.accept(chunk);
                            }
                          });
                    }
                  }
                } catch (IOException eof) {
                  enqueue(
                      () -> {
                        stopStdinRef();
                        if (!closing.get() && !exitRequested.get()) onEnd.run();
                      });
                }
              },
              "jvp-nodeloop-stdin");
      reader.setDaemon(true);
      stdinThread = reader;
      reader.start();
    }
  }

  public void pauseStdin() {
    stopStdinRef();
  }

  private void stopStdinRef() {
    synchronized (stdinLock) {
      if (!stdinActive) return;
      stdinActive = false;
      unref();
    }
  }

  /**
   * Drains pending callbacks and blocks until all active handles are released, {@code
   * process.exit()} is requested, or the loop is closed/aborted by JVK cancellation.
   */
  public int drainUntilDone() {
    while (!closing.get() && !exitRequested.get()) {
      Runnable next = queue.poll();
      if (next != null) {
        if (next != WAKEUP) next.run();
        continue;
      }
      if (activeRefs.get() <= 0) break;
      try {
        Runnable waited = queue.take();
        if (waited != WAKEUP && !closing.get() && !exitRequested.get()) {
          waited.run();
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    return exitCode;
  }

  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) return;
    for (TimerEntry entry : timers.values()) {
      if (entry.alive().compareAndSet(true, false)) {
        entry.future().cancel(false);
      }
    }
    timers.clear();
    scheduler.shutdownNow();
    Thread reader;
    synchronized (stdinLock) {
      stdinActive = false;
      reader = stdinThread;
    }
    if (reader != null) {
      reader.interrupt();
    }
    queue.clear();
    queue.offer(WAKEUP);
  }
}
