package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.espresso.impl.Method;
import com.oracle.truffle.espresso.impl.ObjectKlass;
import com.oracle.truffle.espresso.io.Checks;
import com.oracle.truffle.espresso.io.Throw;
import com.oracle.truffle.espresso.io.TruffleIO;
import com.oracle.truffle.espresso.meta.Meta;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import java.io.IOException;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import org.graalvm.polyglot.Context;

/**
 * Isolated POSIX write convenience substitution for Guest Files.setPosixFilePermissions.
 * Only handles the current Context's default TrufflePath; other providers run the original
 * Files.getFileAttributeView -> setPermissions flow without re-entering this substitution.
 */
public final class FilePosixPermissionsSubstitution extends JavaSubstitution {
    public static final Factory SET_POSIX_FILE_PERMISSIONS = new Factory(
            "setPosixFilePermissions", "Ljava/nio/file/Files;", "Ljava/nio/file/Path;",
            new String[]{"Ljava/nio/file/Path;", "Ljava/util/Set;"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            FilePosixPermissionsSubstitution::new);

    private volatile EspressoContext verifiedContext;
    private volatile boolean verifiedRuntime;

    public FilePosixPermissionsSubstitution() { super(SET_POSIX_FILE_PERMISSIONS); }

    @Override public JavaSubstitution split() { return new FilePosixPermissionsSubstitution(); }

    @Override @TruffleBoundary public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        var meta = context.getMeta();
        var io = context.getTruffleIO();
        var path = (StaticObject) args[0];
        var perms = (StaticObject) args[1];

        if (!isSupportedRuntime(context) || StaticObject.isNull(path)
                || !isDefaultTrufflePath(path, context, io, meta)) {
            return invokeOriginalFlow(path, perms, context, meta);
        }

        Checks.nullCheck(perms, context);
        Set<PosixFilePermission> hostPermissions = toHostPermissions(perms, context, meta);
        var file = (TruffleFile) io.sun_nio_fs_TrufflePath_0file.getHiddenObject(path);
        try {
            file.setPosixPermissions(hostPermissions);
            return path;
        } catch (IOException failure) {
            throw Throw.throwIOException(failure, context);
        } catch (SecurityException denied) {
            throw Throw.throwSecurityException(denied, context);
        } catch (UnsupportedOperationException unsupported) {
            throw Throw.throwUnsupported(unsupported.getMessage(), context);
        }
    }

    private static StaticObject invokeOriginalFlow(
            StaticObject path, StaticObject perms, EspressoContext context, Meta meta) {
        ObjectKlass filesKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.Files"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass posixViewKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.attribute.PosixFileAttributeView"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass linkOptionKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.LinkOption"),
                StaticObject.NULL, StaticObject.NULL);

        Method getView = filesKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("getFileAttributeView"),
                context.getSignatures().lookupValidSignature(
                        "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/FileAttributeView;"));
        StaticObject emptyOptions = context.getAllocator().createNewReferenceArray(linkOptionKlass, 0);
        StaticObject view = (StaticObject) getView.invokeDirectStatic(
                path, posixViewKlass.mirror(), emptyOptions);
        if (StaticObject.isNull(view)) {
            throw Throw.throwUnsupported("", context);
        }
        Method setPerms = posixViewKlass.lookupMethod(
                meta.getNames().getOrCreate("setPermissions"),
                context.getSignatures().lookupValidSignature("(Ljava/util/Set;)V"));
        setPerms.invokeDirectInterface(view, perms);
        return path;
    }

    private static boolean isDefaultTrufflePath(
            StaticObject path, EspressoContext context, TruffleIO io, Meta meta) {
        if (path.getKlass() != io.sun_nio_fs_TrufflePath) {
            return false;
        }
        ObjectKlass pathKlass = io.sun_nio_fs_TrufflePath;
        Method getFileSystem = pathKlass.lookupMethod(
                meta.getNames().getOrCreate("getFileSystem"),
                context.getSignatures().lookupValidSignature("()Ljava/nio/file/FileSystem;"));
        StaticObject pathFs = (StaticObject) getFileSystem.invokeDirectVirtual(path);

        ObjectKlass fileSystemsKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.FileSystems"),
                StaticObject.NULL, StaticObject.NULL);
        Method getDefault = fileSystemsKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("getDefault"),
                context.getSignatures().lookupValidSignature("()Ljava/nio/file/FileSystem;"));
        StaticObject defaultFs = (StaticObject) getDefault.invokeDirectStatic();
        return pathFs == defaultFs;
    }

    private static Set<PosixFilePermission> toHostPermissions(
            StaticObject guestSet, EspressoContext context, Meta meta) {
        ObjectKlass setKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.util.Set"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass iteratorKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.util.Iterator"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass permKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.attribute.PosixFilePermission"),
                StaticObject.NULL, StaticObject.NULL);

        Method iteratorMethod = setKlass.lookupMethod(
                meta.getNames().getOrCreate("iterator"),
                context.getSignatures().lookupValidSignature("()Ljava/util/Iterator;"));
        Method hasNextMethod = iteratorKlass.lookupMethod(
                meta.getNames().getOrCreate("hasNext"),
                context.getSignatures().lookupValidSignature("()Z"));
        Method nextMethod = iteratorKlass.lookupMethod(
                meta.getNames().getOrCreate("next"),
                context.getSignatures().lookupValidSignature("()Ljava/lang/Object;"));
        Method nameMethod = permKlass.lookupMethod(
                meta.getNames().getOrCreate("name"),
                context.getSignatures().lookupValidSignature("()Ljava/lang/String;"));

        StaticObject iterator = (StaticObject) iteratorMethod.invokeDirectInterface(guestSet);
        EnumSet<PosixFilePermission> result = EnumSet.noneOf(PosixFilePermission.class);
        while ((Boolean) hasNextMethod.invokeDirectInterface(iterator)) {
            StaticObject element = (StaticObject) nextMethod.invokeDirectInterface(iterator);
            Checks.nullCheck(element, context);
            if (element.getKlass() != permKlass) {
                throw meta.throwExceptionWithMessage(
                        meta.java_lang_ClassCastException,
                        "class " + element.getKlass().getExternalName()
                                + " cannot be cast to class java.nio.file.attribute.PosixFilePermission");
            }
            String name = meta.toHostString((StaticObject) nameMethod.invokeDirectVirtual(element));
            result.add(PosixFilePermission.valueOf(name));
        }
        return result;
    }

    private boolean isSupportedRuntime(EspressoContext context) {
        if (verifiedContext == context) return verifiedRuntime;
        String version = property(context, "java.version");
        String os = property(context, "os.name");
        String arch = property(context, "os.arch");
        boolean ok = "Linux".equals(System.getProperty("os.name"))
                && "Linux".equals(os)
                && ("amd64".equals(arch) || "x86_64".equals(arch))
                && "25.0.5.0.3".equals(version)
                && "25.5.5.0.3".equals(Context.getCurrent().getEngine().getVersion())
                && !context.getEnv().isNativeAccessAllowed()
                && "no-native".equals(context.getLanguage().nativeBackendId())
                && context.getLanguage().useEspressoLibs();
        verifiedRuntime = ok;
        verifiedContext = context;
        return ok;
    }

    private static String property(EspressoContext context, String name) {
        var meta = context.getMeta();
        return meta.toHostString((StaticObject) meta.java_lang_System_getProperty
                .invokeDirectStatic(meta.toGuestString(name)));
    }
}
