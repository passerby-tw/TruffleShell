package org.espressh.runtime;

import java.io.IOException;
import java.util.function.LongConsumer;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;

/**
 * Host-internal SPI for managed guest runtimes sharing JVK lifecycle, IO, interruption, and
 * cleanup ({@code prepare -> create/run -> interrupt -> close}).
 */
interface JvpRuntime extends AutoCloseable {
  String id();

  Engine engine();

  interface Launch {
    /** Optional foreground push hook when invoked as a shell foreground command. */
    LongConsumer attachForeground();

    Context create(ProcessRecord process, ProcessIo io, Object sys);

    int run(Context context, ProcessRecord process, ProcessIo io, Object sys) throws IOException;

    /** Optional cooperative interrupt hook; null delegates to JVK's default stop/cancellation. */
    default Runnable interruptHook() {
      return null;
    }

    /** Optional unblock hook invoked before forced Context cancellation (e.g., wake event loop). */
    default void abort() {}
  }

  @Override
  void close();
}
