package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import org.graalvm.polyglot.Context;

/** Conservative fallback for JDK 25 FileInputStream.isRegularFile0(FileDescriptor). */
public final class FileInputRegularSubstitution extends JavaSubstitution {
    public static final Factory IS_REGULAR_FILE = new Factory(
            "isRegularFile0", "Ljava/io/FileInputStream;", "Z",
            new String[]{"Ljava/io/FileInputStream;", "Ljava/io/FileDescriptor;"}, true,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            FileInputRegularSubstitution::new);

    private volatile EspressoContext verifiedContext;

    public FileInputRegularSubstitution() { super(IS_REGULAR_FILE); }

    @Override public JavaSubstitution split() { return new FileInputRegularSubstitution(); }

    @Override @TruffleBoundary public Object invoke(Object[] args) {
        requireRuntime(EspressoContext.get(null));
        // Forces FileInputStream.readNBytes() onto the standard chunked read loop.
        return false;
    }

    private void requireRuntime(EspressoContext context) {
        if (verifiedContext == context) return;
        var meta = context.getMeta();
        String version = property(context, "java.version");
        String os = property(context, "os.name");
        String arch = property(context, "os.arch");
        String engine = Context.getCurrent().getEngine().getVersion();
        if (!"Linux".equals(System.getProperty("os.name")) || !"Linux".equals(os)
                || !("amd64".equals(arch) || "x86_64".equals(arch))
                || !"25.0.5.0.3".equals(version)
                || !"25.5.5.0.3".equals(engine)
                || context.getEnv().isNativeAccessAllowed()
                || !"no-native".equals(context.getLanguage().nativeBackendId())
                || !context.getLanguage().useEspressoLibs()) {
            throw meta.throwExceptionWithMessage(meta.java_lang_UnsupportedOperationException,
                    "FIS_REGULAR_UNSUPPORTED_RUNTIME: requires Linux x86_64 Guest25.0.5.0.3"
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
