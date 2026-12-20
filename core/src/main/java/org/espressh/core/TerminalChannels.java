package org.espressh.core;

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** VTS-owned byte endpoints. No Context, execution object or guest callback. */
final class TerminalChannels implements AutoCloseable {
    private final OutputStream out,err;
    // The pipe monitor also guards foreground selection and reader state,
    // so eligibility and removal of input bytes are one operation.
    private final BytePipe inputQueue;
    private final Map<Long, InputEndpoint> readers = new HashMap<>();
    private long foregroundPid;
    private final boolean echoOnRead;
    private boolean closed, eof, skipEditedLf;
    private BytePipe frontendOutput;
    private boolean echoAfterCr;
    private int echoAsciiTail;
    private long echoPid;
    private final java.util.concurrent.atomic.AtomicLong echoReset = new java.util.concurrent.atomic.AtomicLong();
    private long echoSeenReset;
    TerminalChannels(OutputStream out,OutputStream err,int capacity,boolean echoOnRead) {
        this.out=Objects.requireNonNull(out);this.err=Objects.requireNonNull(err);
        inputQueue = new BytePipe(capacity);
        this.echoOnRead = echoOnRead;
    }
    TerminalChannels(int capacity) {
        this(new BytePipe(capacity), capacity);
    }
    private TerminalChannels(BytePipe output, int capacity) {
        this(output.output(), output.output(), capacity, false);
        frontendOutput=output;
    }
    InputStream frontendOutput() {
        if(frontendOutput==null)throw new KernelException(ErrorCode.INVALID_STATE,"Frontend uses borrowed Host output");
        return frontendOutput.input();
    }
    private InputEndpoint reader(long pid) {
        if(closed)throw new KernelException(ErrorCode.RESOURCE_CLOSED,"Terminal channels closed");
        if(pid<=0)throw new IllegalArgumentException("Invalid attachment");
        return readers.computeIfAbsent(pid, InputEndpoint::new);
    }

    private final class InputEndpoint extends InputStream {
        private final long pid;
        private boolean released;
        private boolean commandInterrupted;
        private boolean shellInterruptPending;
        private boolean skipInitialLf;
        private int lastByte = -1;

        InputEndpoint(long pid) {
            this.pid = pid;
        }

        private void checkReadable() throws IOException {
            if (closed || released) throw new IOException("RESOURCE_CLOSED");
            if (commandInterrupted) throw new IOException("Command input interrupted");
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            int count = take(bytes, offset, length, 0);
            if (echoOnRead && count > 0) echo(pid, bytes, offset, count);
            return count;
        }

        private int take(byte[] bytes, int offset, int length, long timeoutMillis) throws IOException {
            long deadline = timeoutMillis > 0
                    ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis) : 0;
            synchronized (inputQueue) {
                while (true) {
                    checkReadable();
                    if (foregroundPid == pid) {
                        if (shellInterruptPending) {
                            shellInterruptPending = false;
                            lastByte = 3;
                            bytes[offset] = 3;
                            return 1;
                        }
                        // A ready pipe read cannot release the monitor between
                        // checking foreground ownership and consuming bytes.
                        if (eof || inputQueue.input().available() > 0) {
                            if (skipInitialLf || skipEditedLf) {
                                skipEditedLf = false;
                                skipInitialLf = false;
                                int value = inputQueue.input().read();
                                if (value == '\n') continue;
                                if (value < 0) return -1;
                                bytes[offset] = (byte) value;
                                lastByte = value;
                                return 1;
                            }
                            int count = inputQueue.input().read(bytes, offset, length);
                            if (count > 0) lastByte = bytes[offset + count - 1] & 0xff;
                            return count;
                        }
                    }
                    try {
                        if (timeoutMillis <= 0) {
                            inputQueue.wait();
                        } else {
                            long left = deadline - System.nanoTime();
                            if (left <= 0) return VirtualTerminalService.KeyInput.TIMEOUT;
                            TimeUnit.NANOSECONDS.timedWait(inputQueue, left);
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Terminal input interrupted");
                    }
                }
            }
        }

        @Override public int available() throws IOException {
            synchronized (inputQueue) {
                checkReadable();
                if (foregroundPid != pid) return 0;
                int queued = inputQueue.input().available();
                return shellInterruptPending && queued < Integer.MAX_VALUE ? queued + 1 : queued;
            }
        }
    }

    VirtualTerminalService.KeyInput keyInput(long pid) throws IOException {
        InputEndpoint endpoint;
        synchronized (inputQueue) {
            endpoint = readers.get(pid);
            if (endpoint == null || endpoint.released) throw new IOException("RESOURCE_CLOSED");
        }
        byte[] one = new byte[1];
        return timeout -> {
            synchronized (inputQueue) {
                int count = endpoint.take(one, 0, 1, timeout);
                if (count < 0) return count;
                // Finish an edited CRLF even if the next byte goes to another endpoint.
                if (one[0] == '\r') {
                    skipEditedLf = true;
                    endpoint.lastByte = '\n';
                }
                return one[0] & 0xff;
            }
        };
    }

    boolean offerInput(byte[] bytes) throws IOException {
        return inputQueue.offer(bytes);
    }

    ProcessIo endpoint(long pid) {
        synchronized (inputQueue) {
            return ProcessIo.borrowed(reader(pid), output(out), output(err));
        }
    }

    void setForeground(long pid) {
        synchronized (inputQueue) {
            foregroundPid = pid;
            inputQueue.notifyAll();
        }
    }

    /** Finish a shell's CRLF delimiter when CR already ended the command line. */
    void completeShellLine(long shell, long child) {
        synchronized (inputQueue) {
            var prior = readers.get(shell);
            if (prior != null && prior.lastByte == '\r') reader(child).skipInitialLf = true;
        }
    }

    void writeInput(byte[] bytes) throws IOException {
        inputQueue.output().write(bytes);
    }
    /** Display copy only; foreground input remains byte-for-byte unchanged. */
    void echo(long pid, byte[] bytes) throws IOException {
        echo(pid, bytes, 0, bytes.length);
    }
    private void echo(long pid, byte[] bytes, int offset, int count) throws IOException {
        synchronized(out) {
            long reset = echoReset.get();
            if (echoPid != pid || echoSeenReset != reset) {
                echoAsciiTail = 0;
                echoAfterCr = false;
                echoPid = pid;
                echoSeenReset = reset;
            }
            ByteArrayOutputStream display = new ByteArrayOutputStream();
            for (int i = offset; i < offset + count; ++i) {
                byte b = bytes[i];
                if (b == 8 || b == 127) {
                    if (echoAsciiTail > 0) {
                        display.write(8); display.write(' '); display.write(8);
                        echoAsciiTail--;
                    }
                } else if (b == '\r') { display.write('\r'); display.write('\n'); echoAsciiTail = 0; }
                else if (b == '\n') {
                    if (!echoAfterCr) { display.write('\r'); display.write('\n'); }
                    echoAsciiTail = 0;
                } else {
                    display.write(b);
                    // No Unicode cell-width guessing or canonical input buffering.
                    if (b >= 32 && b < 127) {
                        if (echoAsciiTail < Integer.MAX_VALUE) echoAsciiTail++;
                    } else echoAsciiTail = 0;
                }
                echoAfterCr = b == '\r';
            }
            output(out).write(display.toByteArray());
            out.flush();
        }
    }
    private OutputStream output(OutputStream borrowed) {
        return new OutputStream() {
            private void check() throws IOException { synchronized(inputQueue){if(closed)throw new IOException("Terminal closed");} }
            @Override public void write(int value) throws IOException {check();synchronized(borrowed){borrowed.write(value);} }
            @Override public void write(byte[] bytes,int off,int len) throws IOException {check();synchronized(borrowed){borrowed.write(bytes,off,len);} }
            @Override public void flush() throws IOException { synchronized(inputQueue){if(closed)return;} synchronized(borrowed){borrowed.flush();} }
        };
    }
    void resetForInterrupt(long pid) throws IOException {
        synchronized (inputQueue) {
            echoReset.incrementAndGet();
            inputQueue.discardPending();
            skipEditedLf = false;
            reader(pid).shellInterruptPending = true;
            inputQueue.notifyAll();
        }
    }
    void interruptCommandRead(long pid) throws IOException {
        synchronized (inputQueue) {
            if (closed || eof) throw new IOException("RESOURCE_CLOSED");
            reader(pid).commandInterrupted = true;
            inputQueue.notifyAll();
        }
    }
    void clearCommandInterrupt(long pid) {
        synchronized (inputQueue) {
            var reader = readers.get(pid);
            if (reader != null) reader.commandInterrupted = false;
        }
    }
    void release(long pid) {
        synchronized (inputQueue) {
            var reader = readers.remove(pid);
            if (reader != null) {
                reader.released = true;
                inputQueue.notifyAll();
            }
        }
    }
    void inputEnded() {
        synchronized (inputQueue) {
            eof = true;
            try {
                inputQueue.output().close();
            } catch (IOException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }
    @Override public void close() {
        synchronized (inputQueue) {
            closed = true;
            readers.clear();
            inputQueue.close();
            if (frontendOutput != null) frontendOutput.close();
        }
    }
}
