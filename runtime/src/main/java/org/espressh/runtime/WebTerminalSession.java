package org.espressh.runtime;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Base64;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.VirtualTerminalService;

/**
 * Per-tab host state for {@link WebConsole}: owns a bounded 256 KiB output ring buffer with
 * monotonic sequence numbers, bounded VTS input, and close-intent tracking.
 * Network I/O never runs under the buffer lock or VTS monitor.
 */
final class WebTerminalSession {
  static final int RING_CAPACITY_BYTES = 256 * 1024;
  static final int MAX_EVENTS = 4096;
  static final int MAX_CHUNK_BYTES = 8 * 1024;
  static final int MAX_INPUT_BYTES = 32 * 1024;
  static final int INPUT_CAPACITY_BYTES = 2 * MAX_INPUT_BYTES;

  enum State {
    STARTING,
    RUNNING,
    CLOSING,
    CLEANUP_FAILED,
    CLOSED
  }

  record Event(long vtId, long sequence, String type, String data) {
    String toJson() {
      StringBuilder sb = new StringBuilder(data.length() + 64);
      sb.append("{\"vtId\":").append(vtId)
          .append(",\"seq\":").append(sequence)
          .append(",\"type\":\"").append(type)
          .append("\",\"data\":\"").append(data).append("\"}");
      return sb.toString();
    }
  }

  private record RingEntry(String type, byte[] payload) {}

  private final long vtId;
  private final String label;
  private final VirtualTerminalService vts;
  private final Runnable onOutputAvailable;
  private final Object ringLock = new Object();
  private final RingEntry[] ring = new RingEntry[MAX_EVENTS];
  private int ringBytes;
  private long nextSeq = 1L;
  private long firstSeq = 1L;
  private long closedAtNanos;
  private boolean closedEventEmitted;

  private volatile State state = State.STARTING;
  private volatile long frontendId = -1L;
  private volatile long rootPid = -1L;
  private volatile VirtualTerminalService.CloseIntent pendingClose;
  private volatile WebLineEditor lineEditor;
  private boolean lostScheduled;

  private final RingOutputStream outStream = new RingOutputStream(this, "out");
  private final RingOutputStream errStream = new RingOutputStream(this, "err");

  WebTerminalSession(
      long vtId,
      String label,
      VirtualTerminalService vts,
      Runnable onOutputAvailable) {
    this.vtId = vtId;
    this.label = label;
    this.vts = vts;
    this.onOutputAvailable = onOutputAvailable;
  }

  long vtId() { return vtId; }
  String label() { return label; }
  State state() { return state; }
  long closedAtNanos() { return closedAtNanos; }
  long frontendId() { return frontendId; }
  long rootPid() { return rootPid; }
  OutputStream out() { return outStream; }
  OutputStream err() { return errStream; }
  synchronized void attach(VirtualTerminalService.Terminal terminal, long rootPid) {
    this.rootPid = rootPid;
    this.frontendId = terminal.frontendId();
    state = State.RUNNING;
  }

  synchronized WebLineEditor prepareLineEditor(int cols, int rows) throws IOException {
    if (state != State.STARTING || lineEditor != null) throw new IllegalStateException();
    lineEditor = new WebLineEditor(vtId, cols, rows, outStream);
    return lineEditor;
  }

  void resizeLineEditor(int cols, int rows) {
    WebLineEditor editor = this.lineEditor;
    if (editor != null) {
      editor.resize(cols, rows);
    }
  }

  // Serialize DELETE with the shell cleanup callback. A shell may finish while the
  // rest of the foreground chain is still stopping under JVK.closeFrontend().
  synchronized VirtualTerminalService.CloseIntent requestClose() {
    if (state != State.RUNNING || lostScheduled) return null;
    if (pendingClose != null) return pendingClose;
    var intent = vts.requestClose(frontendId);
    if (intent.result() == VirtualTerminalService.CloseResult.STOP_FOREGROUND) {
      state = State.CLOSING;
      stopInput();
    } else {
      pendingClose = intent;
    }
    return intent;
  }

  synchronized void decide(long token, VirtualTerminalService.Decision decision) {
    if (pendingClose == null || pendingClose.token() != token || state != State.RUNNING) {
      throw new KernelException(ErrorCode.INVALID_STATE, "No matching close intent");
    }
    vts.decide(pendingClose, decision);
    pendingClose = null;
  }

  synchronized boolean markLostOnce() {
    if (frontendId < 0 || state == State.CLOSED || state == State.CLOSING
        || lostScheduled) return false;
    lostScheduled = true;
    stopInput();
    return true;
  }

  private void stopInput() {
    WebLineEditor editor = this.lineEditor;
    this.lineEditor = null;
    if (editor != null) {
      editor.close();
    }
  }

  synchronized boolean finish(boolean fromShell, Throwable failure) {
    if (state == State.CLOSED || state == State.CLEANUP_FAILED
        || (fromShell && state == State.CLOSING)) return false;
    stopInput();
    pendingClose = null;
    // Borrowed ProcessIo streams may outlive the session in JVK's process history.
    outStream.detach();
    errStream.detach();
    synchronized (ringLock) {
      closedEventEmitted = true;
      closedAtNanos = System.nanoTime();
      state = failure == null ? State.CLOSED : State.CLEANUP_FAILED;
      appendLocked(failure == null ? "closed" : "cleanup_failed", new byte[0]);
    }
    onOutputAvailable.run();
    return true;
  }

  /** Accept a whole request or report backpressure without waiting for the foreground reader. */
  synchronized boolean enqueueInput(byte[] bytes) {
    if (state != State.RUNNING || lostScheduled) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Terminal is closed");
    }
    if (bytes.length > MAX_INPUT_BYTES) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Input exceeds 32 KiB limit");
    }
    try {
      return vts.offerInput(frontendId, bytes);
    } catch (IOException closed) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Terminal is closed", closed);
    }
  }

  /** Queue a host-generated open_editor event (never spoofable via stdout/stderr). */
  boolean enqueueEditorOpen(String absPath) {
    if (state != State.RUNNING || absPath == null || absPath.isEmpty()) return false;
    byte[] payload =
        ("{\"path\":\"" + WebFileService.escapeJsonFull(absPath) + "\"}")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (payload.length > MAX_CHUNK_BYTES) return false;
    synchronized (ringLock) {
      if (closedEventEmitted) return false;
      appendLocked("open_editor", payload);
    }
    onOutputAvailable.run();
    return true;
  }

  /** Sequence numbers are contiguous, so replay never has to rescan the ring. */
  Event pollNextEvent(long afterSeq) {
    long seq;
    RingEntry entry;
    synchronized (ringLock) {
      if (afterSeq < firstSeq - 1) {
        return new Event(vtId, firstSeq - 1, "gap", Long.toString(firstSeq));
      }
      if (afterSeq >= nextSeq - 1) return null;
      seq = afterSeq + 1;
      entry = ring[(int) (seq % MAX_EVENTS)];
    }
    return new Event(vtId, seq, entry.type(), Base64.getEncoder().encodeToString(entry.payload()));
  }

  private void appendBytes(String type, byte[] data, int off, int len) {
    if (len <= 0) return;
    int pos = off;
    int end = off + len;
    synchronized (ringLock) {
      if (closedEventEmitted) return;
      while (pos < end) {
        int count = Math.min(MAX_CHUNK_BYTES, end - pos);
        byte[] slice = Arrays.copyOfRange(data, pos, pos + count);
        appendLocked(type, slice);
        pos += count;
      }
    }
    onOutputAvailable.run();
  }

  private void appendLocked(String type, byte[] payload) {
    while (ringBytes + payload.length > RING_CAPACITY_BYTES || nextSeq - firstSeq >= MAX_EVENTS) {
      int index = (int) (firstSeq++ % MAX_EVENTS);
      ringBytes -= ring[index].payload().length;
      ring[index] = null;
    }
    ring[(int) (nextSeq++ % MAX_EVENTS)] = new RingEntry(type, payload);
    ringBytes += payload.length;
  }

  private static final class RingOutputStream extends OutputStream {
    private volatile WebTerminalSession owner;
    private final String type;

    RingOutputStream(WebTerminalSession owner, String type) {
      this.owner = owner;
      this.type = type;
    }

    void detach() {
      owner = null;
    }

    @Override
    public void write(int b) {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) {
      java.util.Objects.checkFromIndexSize(off, len, b.length);
      WebTerminalSession session = owner;
      if (session != null) session.appendBytes(type, b, off, len);
    }
  }
}
