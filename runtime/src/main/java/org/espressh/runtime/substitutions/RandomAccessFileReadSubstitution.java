package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.espresso.io.FDAccess;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import org.graalvm.polyglot.Context;

/** RandomAccessFile.read0()I and getFilePointer()J through Espresso's existing TruffleIO. */
public final class RandomAccessFileReadSubstitution extends JavaSubstitution {
    public static final Factory READ0 = new Factory(
            "read0", "Ljava/io/RandomAccessFile;", "I",
            new String[]{}, true,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new RandomAccessFileReadSubstitution(Mode.READ0));
    public static final Factory GET_FILE_POINTER = new Factory(
            "getFilePointer", "Ljava/io/RandomAccessFile;", "J",
            new String[]{}, true,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new RandomAccessFileReadSubstitution(Mode.GET_FILE_POINTER));

    private enum Mode { READ0, GET_FILE_POINTER }

    private final Mode mode;
    private volatile EspressoContext verifiedContext;

    private RandomAccessFileReadSubstitution(Mode mode) {
        super(mode == Mode.READ0 ? READ0 : GET_FILE_POINTER);
        this.mode = mode;
    }

    @Override public JavaSubstitution split() { return new RandomAccessFileReadSubstitution(mode); }

    @Override @TruffleBoundary public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        requireRuntime(context);
        var self = (StaticObject) args[0];
        if (mode == Mode.GET_FILE_POINTER) {
            return context.getTruffleIO().position(self, FDAccess.forRandomAccessFile());
        }
        byte[] buffer = new byte[1];
        int n = context.getTruffleIO().readBytes(
                self, FDAccess.forRandomAccessFile(), buffer, 0, 1);
        return n < 0 ? -1 : buffer[0] & 0xff;
    }

    private void requireRuntime(EspressoContext context) {
        if (verifiedContext == context) return;
        var meta = context.getMeta();
        String version = property(context, "java.version");
        String os = property(context, "os.name");
        String arch = property(context, "os.arch");
        if (!"Linux".equals(System.getProperty("os.name")) || !"Linux".equals(os)
                || !("amd64".equals(arch) || "x86_64".equals(arch))
                || !"25.0.5.0.3".equals(version)
                || !"25.5.5.0.3".equals(Context.getCurrent().getEngine().getVersion())
                || context.getEnv().isNativeAccessAllowed()
                || !"no-native".equals(context.getLanguage().nativeBackendId())
                || !context.getLanguage().useEspressoLibs()) {
            throw meta.throwExceptionWithMessage(meta.java_lang_UnsupportedOperationException,
                    "RAF_UNSUPPORTED_RUNTIME: requires Linux x86_64 Guest25.0.5.0.3"
                    + " / Espresso25.5.5.0.3 / native=false / no-native / EspressoLibs");
        }
        verifiedContext = context;
    }

    private static String property(EspressoContext context, String name) {
        var meta = context.getMeta();
        return meta.toHostString((StaticObject) meta.java_lang_System_getProperty
                .invokeDirectStatic(meta.toGuestString(name)));
    }
}
