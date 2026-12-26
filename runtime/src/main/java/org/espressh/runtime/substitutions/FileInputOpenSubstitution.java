package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.espresso.io.Checks;
import com.oracle.truffle.espresso.io.FDAccess;
import com.oracle.truffle.espresso.io.Throw;
import com.oracle.truffle.espresso.io.TruffleIO;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.EspressoException;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import java.nio.file.StandardOpenOption;
import java.util.EnumSet;
import java.util.Set;
import org.graalvm.polyglot.Context;

/**
 * Matches JDK {@code FileInputStream.open0(String)} contract on Linux by rejecting directories
 * with {@code FileNotFoundException} before opening the underlying {@link TruffleIO} channel.
 */
public final class FileInputOpenSubstitution extends JavaSubstitution {
    private static final Set<StandardOpenOption> READ_ONLY = EnumSet.of(StandardOpenOption.READ);

    public static final Factory OPEN0 = new Factory(
            "open0", "Ljava/io/FileInputStream;", "V",
            new String[]{"Ljava/io/FileInputStream;", "Ljava/lang/String;"}, true,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            FileInputOpenSubstitution::new);

    private volatile EspressoContext verifiedContext;

    public FileInputOpenSubstitution() {
        super(OPEN0);
    }

    @Override
    public JavaSubstitution split() {
        return new FileInputOpenSubstitution();
    }

    @Override
    @TruffleBoundary
    public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        requireRuntime(context);
        StaticObject self = Checks.nullCheck((StaticObject) args[0], context);
        StaticObject guestPath = Checks.nullCheck((StaticObject) args[1], context);
        String path = context.getMeta().toHostString(guestPath);
        TruffleIO io = context.getTruffleIO();
        if (path.isEmpty() || path.indexOf('\0') >= 0) {
            throw Throw.throwFileNotFoundException(path, context);
        }
        TruffleFile target;
        try {
            target = io.getInternalTruffleFile(path);
            if (target.isDirectory()) {
                throw Throw.throwFileNotFoundException(path + " (Is a directory)", context);
            }
        } catch (SecurityException denied) {
            throw Throw.throwSecurityException(denied, context);
        }
        try {
            io.open(self, FDAccess.forFileInputStream(), path, READ_ONLY);
            return StaticObject.NULL;
        } catch (EspressoException failure) {
            // Match Target_java_io_FileInputStream.open0: open failures map to FileNotFoundException.
            throw Throw.throwFileNotFoundException(path, context);
        }
    }

    private void requireRuntime(EspressoContext context) {
        if (verifiedContext == context) return;
        var meta = context.getMeta();
        String guest = property(context, "java.version");
        String engine = Context.getCurrent().getEngine().getVersion();
        String os = property(context, "os.name");
        String arch = property(context, "os.arch");
        boolean supported = ("25.4.4.1.1".equals(engine) && "25.0.4.1.1".equals(guest))
                || ("25.5.5.0.3".equals(engine) && "25.0.5.0.3".equals(guest));
        if (!"Linux".equals(System.getProperty("os.name")) || !"Linux".equals(os)
                || !("amd64".equals(arch) || "x86_64".equals(arch))
                || !supported
                || context.getEnv().isNativeAccessAllowed()
                || !"no-native".equals(context.getLanguage().nativeBackendId())
                || !context.getLanguage().useEspressoLibs()) {
            throw meta.throwExceptionWithMessage(meta.java_lang_UnsupportedOperationException,
                    "FIS_OPEN_UNSUPPORTED_RUNTIME: requires Linux x86_64 "
                            + "(Espresso25.4.4.1.1/Guest25.0.4.1.1 or Espresso25.5.5.0.3/Guest25.0.5.0.3) "
                            + "/ native=false / no-native / EspressoLibs");
        }
        verifiedContext = context;
    }

    private static String property(EspressoContext context, String name) {
        var meta = context.getMeta();
        return meta.toHostString((StaticObject) meta.java_lang_System_getProperty
                .invokeDirectStatic(meta.toGuestString(name)));
    }
}
