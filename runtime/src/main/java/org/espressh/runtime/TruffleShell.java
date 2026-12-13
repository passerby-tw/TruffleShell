package org.espressh.runtime;

import org.espressh.api.JvkSystem;

/** One executable entry for Host boot. Unmanaged Guest calls fail cleanly. */
public final class TruffleShell {
    private TruffleShell() {}

    public static void main(String[] args) throws Exception {
        if (guestVm()) {
            // A broken or unmanaged Guest must fail here, never bootstrap a Host kernel.
            JvkSystem.current();
            throw new IllegalStateException("ACCESS_DENIED: TruffleShell cannot be bootstrapped inside a Guest JVM");
        } else {
            HostLauncher.main(args);
        }
    }

    private static boolean guestVm() {
        try {
            Class.forName("com.oracle.truffle.espresso.polyglot.Polyglot", false,
                    TruffleShell.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException hostVm) {
            return false;
        }
    }
}
