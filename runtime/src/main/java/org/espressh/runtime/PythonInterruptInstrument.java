package org.espressh.runtime;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.ThreadLocalAction;
import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.instrumentation.TruffleInstrument;
import com.oracle.truffle.api.source.Source;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import org.graalvm.polyglot.Engine;

/** Delivers a catchable Python exception on the JVP owner thread at a Truffle safepoint. */
@TruffleInstrument.Registration(id = "espressh-python-interrupt", name = "JVK Python interrupt",
    services = PythonInterruptInstrument.class)
public final class PythonInterruptInstrument extends TruffleInstrument {
  private static final String ID = "espressh-python-interrupt";
  private static final Source INTERRUPT = Source.newBuilder("python", "raise KeyboardInterrupt",
      "<espressh-interrupt>").internal(true).build();

  private Env env;

  @Override
  protected void onCreate(Env env) {
    this.env = env;
    env.registerService(this);
  }

  static PythonInterruptInstrument lookup(Engine engine) {
    var descriptor = engine.getInstruments().get(ID);
    var instrument = descriptor == null ? null : descriptor.lookup(PythonInterruptInstrument.class);
    if (instrument == null) throw new IllegalStateException("Missing Python interrupt instrument");
    return instrument;
  }

  record Target(TruffleContext context, Thread owner, CallTarget raise) {}

  Target target() throws IOException {
    return new Target(env.getEnteredContext(), Thread.currentThread(), env.parse(INTERRUPT));
  }

  void interrupt(Target target, BooleanSupplier acknowledge) {
    env.submitThreadLocal(target.context(), new Thread[] {target.owner()},
        new ThreadLocalAction(true, false) {
          @Override
          protected void perform(Access access) {
            if (acknowledge.getAsBoolean()) target.raise().call();
          }
        });
  }
}
