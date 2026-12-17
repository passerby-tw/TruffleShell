package org.espressh.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.espressh.core.BytePipe;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;

/** Host Process projection backed by a direct child Python JVP and bounded BytePipes. */
final class ManagedPythonProcess extends Process {
    static final class Pipes {
        final BytePipe input;
        final BytePipe output;
        final BytePipe error;
        final boolean merged;

        Pipes(boolean pipeIn, boolean pipeOut, boolean pipeErr, boolean merged) {
            this.merged = merged;
            input = pipeIn ? new BytePipe(ManagedProcessEndpoint.MAX_BYTES) : null;
            output = pipeOut ? new BytePipe(ManagedProcessEndpoint.MAX_BYTES) : null;
            error = (!merged && pipeErr) ? new BytePipe(ManagedProcessEndpoint.MAX_BYTES) : null;
        }

        ProcessIo childIo(ProcessIo parentIo) {
            InputStream childIn = input != null ? input.input() : InputStream.nullInputStream();
            OutputStream childOut = output != null ? output.output() : ProcessIo.borrowOutput(parentIo.out());
            OutputStream childErr = merged ? output.output()
                    : (error != null ? error.output() : ProcessIo.borrowOutput(parentIo.err()));
            return new ProcessIo(childIn, childOut, childErr);
        }

        void abort() {
            if (input != null) input.close();
            if (output != null) output.close();
            if (error != null) error.close();
        }
    }

    private final JvkProcessApi owner;
    private final ProcessRecord process;
    private final Pipes pipes;
    private final CompletableFuture<Void> childCleanup;
    private final CompletableFuture<Object> completion;

    ManagedPythonProcess(JvkProcessApi owner, ProcessRecord process,
                         RuntimeProvider.Execution execution, Pipes pipes) {
        this.owner = owner;
        this.process = process;
        this.pipes = pipes;
        this.childCleanup = execution.cleanupCompletion();
        this.completion = CompletableFuture.anyOf(childCleanup, owner.ownerClosedFuture());
    }

    void ownerClosed() { pipes.abort(); }

    private boolean finished() {
        return process.state().terminal() && childCleanup.isDone() && !childCleanup.isCompletedExceptionally();
    }

    @Override public OutputStream getOutputStream() {
        return pipes.input != null ? pipes.input.output() : OutputStream.nullOutputStream();
    }

    @Override public InputStream getInputStream() {
        return pipes.output != null ? pipes.output.input() : InputStream.nullInputStream();
    }

    @Override public InputStream getErrorStream() {
        return pipes.error != null ? pipes.error.input() : InputStream.nullInputStream();
    }

    @Override public long pid() { return process.pid(); }

    @Override public boolean isAlive() { return !finished(); }

    @Override public int exitValue() {
        if (!finished()) throw new IllegalThreadStateException("Child is still alive");
        Integer code = process.outcome().orElseThrow().exitCode();
        return code == null ? 1 : code;
    }

    @Override public int waitFor() throws InterruptedException {
        try {
            completion.get();
        } catch (ExecutionException failed) {
            throw new IllegalStateException("Child cleanup failed", failed.getCause());
        }
        if (!finished()) {
            // Owner closed while waiting; wait briefly for stopOwnedChild or surface interruption.
            try {
                childCleanup.get(10, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException ignored) {
                throw new InterruptedException("Owner closed before child terminated");
            }
        }
        return exitValue();
    }

    @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        if (finished()) return true;
        try {
            completion.get(timeout, unit);
        } catch (TimeoutException expected) {
            return false;
        } catch (ExecutionException failed) {
            throw new IllegalStateException("Child cleanup failed", failed.getCause());
        }
        return finished();
    }

    @Override public void destroy() {
        if (finished()) return;
        try {
            owner.stopChild(process.pid());
        } catch (RuntimeException ignored) {
            // Owner closing or child already terminal.
        }
    }

    @Override public Process destroyForcibly() {
        destroy();
        return this;
    }
}
