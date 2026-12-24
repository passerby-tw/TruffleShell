package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.espresso.io.Checks;
import com.oracle.truffle.espresso.io.Throw;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import java.io.IOException;
import java.nio.file.attribute.FileTime;
import org.graalvm.polyglot.Context;

/** Linux File.setLastModified through the caller's existing Context filesystem. */
public final class FileLastModifiedSubstitution extends JavaSubstitution {
    public static final Factory SET_LAST_MODIFIED_TIME = new Factory(
            "setLastModifiedTime0", "Ljava/io/TruffleFileSystem;", "Z",
            new String[]{"Ljava/io/File;", "J"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            FileLastModifiedSubstitution::new);
    private volatile EspressoContext verifiedContext;

    public FileLastModifiedSubstitution() { super(SET_LAST_MODIFIED_TIME); }

    @Override public JavaSubstitution split() { return new FileLastModifiedSubstitution(); }

    @Override @TruffleBoundary public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        requireRuntime(context);
        var io = context.getTruffleIO();
        var file = Checks.nullCheck((StaticObject) args[0], context);
        var filePath = Checks.nullCheck(io.java_io_File_path.getObject(file), context);
        long time = (Long) args[1];
        String path = context.getMeta().toHostString(filePath);
        // TruffleFile's empty path denotes CWD; empty or NUL paths must fail
        // instead of mutating the Context's working directory.
        if (path.isEmpty() || path.indexOf('\0') >= 0) {
            return false;
        }
        try {
            io.getInternalTruffleFile(path).setLastModifiedTime(FileTime.fromMillis(time));
            return true;
        } catch (IOException failure) {
            return false;
        } catch (SecurityException denied) {
            throw Throw.throwSecurityException(denied, context);
        }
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
                    "FILE_MTIME_UNSUPPORTED_RUNTIME: requires Linux x86_64 Guest25.0.5.0.3"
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
