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
import java.nio.file.LinkOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import org.graalvm.polyglot.Context;

/**
 * Isolated POSIX convenience substitutions for Guest Files.setPosixFilePermissions and
 * Files.getPosixFilePermissions. Only handles the current Context's default TrufflePath;
 * other providers run the original Files flows without re-entering these substitutions.
 */
public final class FilePosixPermissionsSubstitution extends JavaSubstitution {
    public static final Factory SET_POSIX_FILE_PERMISSIONS = new Factory(
            "setPosixFilePermissions", "Ljava/nio/file/Files;", "Ljava/nio/file/Path;",
            new String[]{"Ljava/nio/file/Path;", "Ljava/util/Set;"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new FilePosixPermissionsSubstitution(Mode.SET));
    public static final Factory GET_POSIX_FILE_PERMISSIONS = new Factory(
            "getPosixFilePermissions", "Ljava/nio/file/Files;", "Ljava/util/Set;",
            new String[]{"Ljava/nio/file/Path;", "[Ljava/nio/file/LinkOption;"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new FilePosixPermissionsSubstitution(Mode.GET));

    private enum Mode { SET, GET }

    private final Mode mode;
    private volatile EspressoContext verifiedContext;
    private volatile boolean verifiedRuntime;

    private FilePosixPermissionsSubstitution(Mode mode) {
        super(mode == Mode.SET ? SET_POSIX_FILE_PERMISSIONS : GET_POSIX_FILE_PERMISSIONS);
        this.mode = mode;
    }

    @Override public JavaSubstitution split() { return new FilePosixPermissionsSubstitution(mode); }

    @Override @TruffleBoundary public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        var meta = context.getMeta();
        var io = context.getTruffleIO();
        var path = (StaticObject) args[0];

        if (mode == Mode.GET) {
            var options = (StaticObject) args[1];
            if (!isSupportedRuntime(context) || StaticObject.isNull(path)
                    || !isDefaultTrufflePath(path, context, io, meta)) {
                return invokeOriginalGetFlow(path, options, context, meta);
            }
            Checks.nullCheck(options, context);
            LinkOption[] hostOptions = toHostLinkOptions(options, context, meta);
            var file = (TruffleFile) io.sun_nio_fs_TrufflePath_0file.getHiddenObject(path);
            try {
                return toGuestPermissions(file.getPosixPermissions(hostOptions), context, meta);
            } catch (IOException failure) {
                throw Throw.throwIOException(failure, context);
            } catch (SecurityException denied) {
                throw Throw.throwSecurityException(denied, context);
            } catch (UnsupportedOperationException unsupported) {
                throw Throw.throwUnsupported(unsupported.getMessage(), context);
            }
        }

        var perms = (StaticObject) args[1];
        if (!isSupportedRuntime(context) || StaticObject.isNull(path)
                || !isDefaultTrufflePath(path, context, io, meta)) {
            return invokeOriginalSetFlow(path, perms, context, meta);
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

    private static StaticObject invokeOriginalSetFlow(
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

    private static StaticObject invokeOriginalGetFlow(
            StaticObject path, StaticObject options, EspressoContext context, Meta meta) {
        ObjectKlass filesKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.Files"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass posixAttrsKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.attribute.PosixFileAttributes"),
                StaticObject.NULL, StaticObject.NULL);

        Method readAttrs = filesKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("readAttributes"),
                context.getSignatures().lookupValidSignature(
                        "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/BasicFileAttributes;"));
        StaticObject attrs = (StaticObject) readAttrs.invokeDirectStatic(
                path, posixAttrsKlass.mirror(), options);
        Method permissions = posixAttrsKlass.lookupMethod(
                meta.getNames().getOrCreate("permissions"),
                context.getSignatures().lookupValidSignature("()Ljava/util/Set;"));
        return (StaticObject) permissions.invokeDirectInterface(attrs);
    }

    private static LinkOption[] toHostLinkOptions(
            StaticObject guestOptions, EspressoContext context, Meta meta) {
        int len = guestOptions.length(context.getLanguage());
        if (len == 0) return new LinkOption[0];
        ObjectKlass linkOptionKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.LinkOption"),
                StaticObject.NULL, StaticObject.NULL);
        Method nameMethod = linkOptionKlass.lookupMethod(
                meta.getNames().getOrCreate("name"),
                context.getSignatures().lookupValidSignature("()Ljava/lang/String;"));
        LinkOption[] result = new LinkOption[len];
        for (int i = 0; i < len; i++) {
            StaticObject opt = guestOptions.get(context.getLanguage(), i);
            Checks.nullCheck(opt, context);
            String name = meta.toHostString((StaticObject) nameMethod.invokeDirectVirtual(opt));
            result[i] = LinkOption.valueOf(name);
        }
        return result;
    }

    private static StaticObject toGuestPermissions(
            Set<PosixFilePermission> hostPermissions, EspressoContext context, Meta meta) {
        ObjectKlass enumSetKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.util.EnumSet"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass permKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.nio.file.attribute.PosixFilePermission"),
                StaticObject.NULL, StaticObject.NULL);
        ObjectKlass setKlass = (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName("java.util.Set"),
                StaticObject.NULL, StaticObject.NULL);
        Method noneOf = enumSetKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("noneOf"),
                context.getSignatures().lookupValidSignature("(Ljava/lang/Class;)Ljava/util/EnumSet;"));
        Method valueOf = permKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("valueOf"),
                context.getSignatures().lookupValidSignature(
                        "(Ljava/lang/String;)Ljava/nio/file/attribute/PosixFilePermission;"));
        Method add = setKlass.lookupMethod(
                meta.getNames().getOrCreate("add"),
                context.getSignatures().lookupValidSignature("(Ljava/lang/Object;)Z"));

        StaticObject guestSet = (StaticObject) noneOf.invokeDirectStatic(permKlass.mirror());
        for (PosixFilePermission perm : hostPermissions) {
            StaticObject guestPerm = (StaticObject) valueOf.invokeDirectStatic(
                    meta.toGuestString(perm.name()));
            add.invokeDirectInterface(guestSet, guestPerm);
        }
        return guestSet;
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
