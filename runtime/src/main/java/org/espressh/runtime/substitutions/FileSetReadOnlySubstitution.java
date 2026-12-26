package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.espresso.io.Checks;
import com.oracle.truffle.espresso.io.Throw;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import java.io.IOException;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import org.graalvm.polyglot.Context;

/** Linux File.setReadOnly through the caller's existing Context filesystem. */
public final class FileSetReadOnlySubstitution extends JavaSubstitution {
    public static final Factory SET_READ_ONLY = new Factory(
            "setReadOnly0", "Ljava/io/TruffleFileSystem;", "Z",
            new String[]{"Ljava/io/File;"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            FileSetReadOnlySubstitution::new);

    private volatile EspressoContext verifiedContext;

    public FileSetReadOnlySubstitution() {
        super(SET_READ_ONLY);
    }

    @Override
    public JavaSubstitution split() {
        return new FileSetReadOnlySubstitution();
    }

    @Override
    @TruffleBoundary
    public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        requireRuntime(context);
        var io = context.getTruffleIO();
        var file = Checks.nullCheck((StaticObject) args[0], context);
        var filePath = Checks.nullCheck(io.java_io_File_path.getObject(file), context);
        String path = context.getMeta().toHostString(filePath);
        if (path.isEmpty() || path.indexOf('\0') >= 0) {
            return false;
        }
        try {
            TruffleFile target = io.getInternalTruffleFile(path);
            Set<PosixFilePermission> current = target.getPosixPermissions();
            EnumSet<PosixFilePermission> updated = current.isEmpty()
                    ? EnumSet.noneOf(PosixFilePermission.class)
                    : EnumSet.copyOf(current);
            updated.remove(PosixFilePermission.OWNER_WRITE);
            updated.remove(PosixFilePermission.GROUP_WRITE);
            updated.remove(PosixFilePermission.OTHERS_WRITE);
            target.setPosixPermissions(updated);
            return true;
        } catch (IOException | UnsupportedOperationException failure) {
            return false;
        } catch (SecurityException denied) {
            throw Throw.throwSecurityException(denied, context);
        }
    }

    private void requireRuntime(EspressoContext context) {
        if (verifiedContext == context) return;
        var meta = context.getMeta();
        String version = property(context, "java.version");
        String engine = Context.getCurrent().getEngine().getVersion();
        String os = property(context, "os.name");
        String arch = property(context, "os.arch");
        boolean supported = ("25.4.4.1.1".equals(engine) && "25.0.4.1.1".equals(version))
                || ("25.5.5.0.3".equals(engine) && "25.0.5.0.3".equals(version));
        if (!"Linux".equals(System.getProperty("os.name")) || !"Linux".equals(os)
                || !("amd64".equals(arch) || "x86_64".equals(arch))
                || !supported
                || context.getEnv().isNativeAccessAllowed()
                || !"no-native".equals(context.getLanguage().nativeBackendId())
                || !context.getLanguage().useEspressoLibs()) {
            throw meta.throwExceptionWithMessage(meta.java_lang_UnsupportedOperationException,
                    "FILE_READONLY_UNSUPPORTED_RUNTIME: requires Linux x86_64 "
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
