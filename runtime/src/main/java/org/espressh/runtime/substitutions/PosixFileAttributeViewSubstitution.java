package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.espresso.impl.Klass;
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
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.graalvm.polyglot.Context;

/**
 * Adds {@code PosixFileAttributeView} / {@code PosixFileAttributes} support to
 * {@code sun.nio.fs.TruffleFileSystemProvider} via {@link TruffleFile}.
 */
public final class PosixFileAttributeViewSubstitution extends JavaSubstitution {
    private static final String PROVIDER = "Lsun/nio/fs/TruffleFileSystemProvider;";
    private static final String VIEW_IMPL = "org.espressh.bootstrap.fs.PosixFileAttributeViewImpl";
    private static final String ATTRS_IMPL = VIEW_IMPL + "$Attributes";

    private static final List<TruffleFile.AttributeDescriptor<?>> POSIX_DESCRIPTORS = List.of(
            TruffleFile.LAST_MODIFIED_TIME,
            TruffleFile.LAST_ACCESS_TIME,
            TruffleFile.CREATION_TIME,
            TruffleFile.IS_REGULAR_FILE,
            TruffleFile.IS_DIRECTORY,
            TruffleFile.IS_SYMBOLIC_LINK,
            TruffleFile.IS_OTHER,
            TruffleFile.SIZE,
            TruffleFile.UNIX_OWNER,
            TruffleFile.UNIX_GROUP,
            TruffleFile.UNIX_PERMISSIONS);

    public static final Factory GET_VIEW = new Factory(
            "getFileAttributeView", PROVIDER, "Ljava/nio/file/attribute/FileAttributeView;",
            new String[]{PROVIDER, "Ljava/nio/file/Path;", "Ljava/lang/Class;", "[Ljava/nio/file/LinkOption;"},
            true, LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new PosixFileAttributeViewSubstitution(Mode.GET_VIEW));

    public static final Factory READ_ATTRS = new Factory(
            "readAttributes", PROVIDER, "Ljava/nio/file/attribute/BasicFileAttributes;",
            new String[]{PROVIDER, "Ljava/nio/file/Path;", "Ljava/lang/Class;", "[Ljava/nio/file/LinkOption;"},
            true, LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new PosixFileAttributeViewSubstitution(Mode.READ_ATTRS));

    public static final Factory VIEW_READ_ATTRS0 = new Factory(
            "readAttributes0", "Lorg/espressh/bootstrap/fs/PosixFileAttributeViewImpl;",
            "Ljava/nio/file/attribute/PosixFileAttributes;",
            new String[]{"Ljava/nio/file/Path;", "Z"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new PosixFileAttributeViewSubstitution(Mode.VIEW_READ_ATTRS0));

    public static final Factory VIEW_SET_PERMS0 = new Factory(
            "setPermissions0", "Lorg/espressh/bootstrap/fs/PosixFileAttributeViewImpl;", "V",
            new String[]{"Ljava/nio/file/Path;", "Z", "Ljava/util/Set;"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new PosixFileAttributeViewSubstitution(Mode.VIEW_SET_PERMS0));

    private enum Mode { GET_VIEW, READ_ATTRS, VIEW_READ_ATTRS0, VIEW_SET_PERMS0 }

    private final Mode mode;
    private volatile EspressoContext verifiedContext;

    private PosixFileAttributeViewSubstitution(Mode mode) {
        super(switch (mode) {
            case GET_VIEW -> GET_VIEW;
            case READ_ATTRS -> READ_ATTRS;
            case VIEW_READ_ATTRS0 -> VIEW_READ_ATTRS0;
            case VIEW_SET_PERMS0 -> VIEW_SET_PERMS0;
        });
        this.mode = mode;
    }

    @Override
    public JavaSubstitution split() {
        return new PosixFileAttributeViewSubstitution(mode);
    }

    @Override
    @TruffleBoundary
    public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        var meta = context.getMeta();
        var io = context.getTruffleIO();
        requireRuntime(context);
        return switch (mode) {
            case GET_VIEW -> getView((StaticObject) args[1], (StaticObject) args[2],
                    (StaticObject) args[3], context, meta, io);
            case READ_ATTRS -> readAttrs((StaticObject) args[1], (StaticObject) args[2],
                    (StaticObject) args[3], context, meta, io);
            case VIEW_READ_ATTRS0 -> viewReadAttrs((StaticObject) args[0], (Boolean) args[1],
                    context, meta, io);
            case VIEW_SET_PERMS0 -> {
                viewSetPerms((StaticObject) args[0], (Boolean) args[1], (StaticObject) args[2],
                        context, meta, io);
                yield StaticObject.NULL;
            }
        };
    }

    private static StaticObject getView(
            StaticObject path, StaticObject typeMirror, StaticObject options,
            EspressoContext context, Meta meta, TruffleIO io) {
        Checks.nullCheck(typeMirror, context);
        Klass typeKlass = typeMirror.getMirrorKlass(meta);
        String typeName = typeKlass.getExternalName();
        boolean followLinks = followLinks(options, context, meta);
        if ("java.nio.file.attribute.BasicFileAttributeView".equals(typeName)) {
            StaticObject trufflePath = toTrufflePath(path, context, meta);
            ObjectKlass basicViewKlass = loadBootKlass(
                    "sun.nio.fs.TruffleBasicFileAttributeView", context, meta);
            StaticObject view = context.getAllocator().createNew(basicViewKlass);
            Method ctor = basicViewKlass.lookupDeclaredMethod(
                    meta.getNames().getOrCreate("<init>"),
                    context.getSignatures().lookupValidSignature("(Lsun/nio/fs/TrufflePath;Z)V"));
            ctor.invokeDirectSpecial(view, trufflePath, followLinks);
            return view;
        }
        if ("java.nio.file.attribute.PosixFileAttributeView".equals(typeName)) {
            StaticObject trufflePath = toTrufflePath(path, context, meta);
            return newPosixView(trufflePath, followLinks, context, meta);
        }
        throw Throw.throwUnsupported("view " + typeName, context);
    }

    private static StaticObject readAttrs(
            StaticObject path, StaticObject typeMirror, StaticObject options,
            EspressoContext context, Meta meta, TruffleIO io) {
        Checks.nullCheck(typeMirror, context);
        Klass typeKlass = typeMirror.getMirrorKlass(meta);
        String typeName = typeKlass.getExternalName();
        boolean followLinks = followLinks(options, context, meta);
        if ("java.nio.file.attribute.BasicFileAttributes".equals(typeName)) {
            StaticObject trufflePath = toTrufflePath(path, context, meta);
            ObjectKlass basicViewKlass = loadBootKlass(
                    "sun.nio.fs.TruffleBasicFileAttributeView", context, meta);
            StaticObject view = context.getAllocator().createNew(basicViewKlass);
            Method ctor = basicViewKlass.lookupDeclaredMethod(
                    meta.getNames().getOrCreate("<init>"),
                    context.getSignatures().lookupValidSignature("(Lsun/nio/fs/TrufflePath;Z)V"));
            ctor.invokeDirectSpecial(view, trufflePath, followLinks);
            Method read = basicViewKlass.lookupDeclaredMethod(
                    meta.getNames().getOrCreate("readAttributes"),
                    context.getSignatures().lookupValidSignature(
                            "()Ljava/nio/file/attribute/BasicFileAttributes;"));
            return (StaticObject) read.invokeDirectVirtual(view);
        }
        if ("java.nio.file.attribute.PosixFileAttributes".equals(typeName)) {
            StaticObject trufflePath = toTrufflePath(path, context, meta);
            return viewReadAttrs(trufflePath, followLinks, context, meta, io);
        }
        throw Throw.throwUnsupported("attributes " + typeName, context);
    }

    private static StaticObject newPosixView(
            StaticObject trufflePath, boolean followLinks, EspressoContext context, Meta meta) {
        ObjectKlass viewKlass = loadAppOrBootKlass(VIEW_IMPL, context, meta);
        StaticObject view = context.getAllocator().createNew(viewKlass);
        Method ctor = viewKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("<init>"),
                context.getSignatures().lookupValidSignature("(Ljava/nio/file/Path;Z)V"));
        ctor.invokeDirectSpecial(view, trufflePath, followLinks);
        return view;
    }

    private static StaticObject viewReadAttrs(
            StaticObject path, boolean followLinks,
            EspressoContext context, Meta meta, TruffleIO io) {
        StaticObject trufflePath = toTrufflePath(path, context, meta);
        TruffleFile file = (TruffleFile) io.sun_nio_fs_TrufflePath_0file.getHiddenObject(trufflePath);
        LinkOption[] opts = followLinks ? new LinkOption[0] : new LinkOption[]{LinkOption.NOFOLLOW_LINKS};
        try {
            TruffleFile.Attributes attrs = file.getAttributes(POSIX_DESCRIPTORS, opts);
            FileTime mtime = attrs.get(TruffleFile.LAST_MODIFIED_TIME);
            FileTime atime = attrs.get(TruffleFile.LAST_ACCESS_TIME);
            FileTime ctime = attrs.get(TruffleFile.CREATION_TIME);
            boolean isRegular = Boolean.TRUE.equals(attrs.get(TruffleFile.IS_REGULAR_FILE));
            boolean isDir = Boolean.TRUE.equals(attrs.get(TruffleFile.IS_DIRECTORY));
            boolean isSymLink = Boolean.TRUE.equals(attrs.get(TruffleFile.IS_SYMBOLIC_LINK));
            boolean isOther = Boolean.TRUE.equals(attrs.get(TruffleFile.IS_OTHER));
            long size = attrs.get(TruffleFile.SIZE);
            UserPrincipal owner = attrs.get(TruffleFile.UNIX_OWNER);
            GroupPrincipal group = attrs.get(TruffleFile.UNIX_GROUP);
            Set<PosixFilePermission> perms = attrs.get(TruffleFile.UNIX_PERMISSIONS);

            ObjectKlass attrsKlass = loadAppOrBootKlass(ATTRS_IMPL, context, meta);
            StaticObject guestAttrs = context.getAllocator().createNew(attrsKlass);
            Method ctor = attrsKlass.lookupDeclaredMethod(
                    meta.getNames().getOrCreate("<init>"),
                    context.getSignatures().lookupValidSignature(
                            "(JJJZZZZJLjava/lang/String;Ljava/lang/String;Ljava/util/Set;)V"));
            ctor.invokeDirectSpecial(
                    guestAttrs,
                    mtime == null ? 0L : mtime.toMillis(),
                    atime == null ? 0L : atime.toMillis(),
                    ctime == null ? 0L : ctime.toMillis(),
                    isRegular,
                    isDir,
                    isSymLink,
                    isOther,
                    size,
                    owner == null ? StaticObject.NULL : meta.toGuestString(owner.getName()),
                    group == null ? StaticObject.NULL : meta.toGuestString(group.getName()),
                    toGuestPermissions(perms, context, meta));
            return guestAttrs;
        } catch (IOException e) {
            throw Throw.throwIOException(e, context);
        } catch (SecurityException e) {
            throw Throw.throwSecurityException(e, context);
        } catch (UnsupportedOperationException e) {
            throw Throw.throwUnsupported(e.getMessage(), context);
        }
    }

    private static void viewSetPerms(
            StaticObject path, boolean followLinks, StaticObject guestPerms,
            EspressoContext context, Meta meta, TruffleIO io) {
        StaticObject trufflePath = toTrufflePath(path, context, meta);
        TruffleFile file = (TruffleFile) io.sun_nio_fs_TrufflePath_0file.getHiddenObject(trufflePath);
        LinkOption[] opts = followLinks ? new LinkOption[0] : new LinkOption[]{LinkOption.NOFOLLOW_LINKS};
        Set<PosixFilePermission> hostPerms = toHostPermissions(guestPerms, context, meta);
        try {
            file.setPosixPermissions(hostPerms, opts);
        } catch (IOException e) {
            throw Throw.throwIOException(e, context);
        } catch (SecurityException e) {
            throw Throw.throwSecurityException(e, context);
        } catch (UnsupportedOperationException e) {
            throw Throw.throwUnsupported(e.getMessage(), context);
        }
    }

    private static StaticObject toTrufflePath(StaticObject path, EspressoContext context, Meta meta) {
        ObjectKlass tpKlass = context.getTruffleIO().sun_nio_fs_TrufflePath;
        Method toTruffle = tpKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("toTrufflePath"),
                context.getSignatures().lookupValidSignature("(Ljava/nio/file/Path;)Lsun/nio/fs/TrufflePath;"));
        return (StaticObject) toTruffle.invokeDirectStatic(path);
    }

    private static boolean followLinks(StaticObject options, EspressoContext context, Meta meta) {
        ObjectKlass tpKlass = context.getTruffleIO().sun_nio_fs_TrufflePath;
        Method follow = tpKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("followLinks"),
                context.getSignatures().lookupValidSignature("([Ljava/nio/file/LinkOption;)Z"));
        return (Boolean) follow.invokeDirectStatic(options);
    }

    private static ObjectKlass loadBootKlass(String name, EspressoContext context, Meta meta) {
        return (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName(name), StaticObject.NULL, StaticObject.NULL);
    }

    private static ObjectKlass loadAppOrBootKlass(String name, EspressoContext context, Meta meta) {
        StaticObject loader = (StaticObject) meta.java_lang_ClassLoader_getSystemClassLoader.invokeDirectStatic();
        return (ObjectKlass) meta.loadKlassOrFail(
                meta.getTypes().fromClassGetName(name), loader, StaticObject.NULL);
    }

    private static StaticObject toGuestPermissions(
            Set<PosixFilePermission> hostPermissions, EspressoContext context, Meta meta) {
        ObjectKlass permKlass = loadBootKlass("java.nio.file.attribute.PosixFilePermission", context, meta);
        ObjectKlass enumSetKlass = loadBootKlass("java.util.EnumSet", context, meta);
        Method noneOf = enumSetKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("noneOf"),
                context.getSignatures().lookupValidSignature("(Ljava/lang/Class;)Ljava/util/EnumSet;"));
        ObjectKlass setKlass = loadBootKlass("java.util.Set", context, meta);
        Method add = setKlass.lookupMethod(
                meta.getNames().getOrCreate("add"),
                context.getSignatures().lookupValidSignature("(Ljava/lang/Object;)Z"));
        Method valueOf = permKlass.lookupDeclaredMethod(
                meta.getNames().getOrCreate("valueOf"),
                context.getSignatures().lookupValidSignature(
                        "(Ljava/lang/String;)Ljava/nio/file/attribute/PosixFilePermission;"));
        StaticObject set = (StaticObject) noneOf.invokeDirectStatic(permKlass.mirror());
        if (hostPermissions != null) {
            for (PosixFilePermission perm : hostPermissions) {
                StaticObject guestPerm = (StaticObject) valueOf.invokeDirectStatic(
                        meta.toGuestString(perm.name()));
                add.invokeDirectInterface(set, guestPerm);
            }
        }
        return set;
    }

    private static Set<PosixFilePermission> toHostPermissions(
            StaticObject guestPerms, EspressoContext context, Meta meta) {
        Checks.nullCheck(guestPerms, context);
        ObjectKlass setKlass = loadBootKlass("java.util.Set", context, meta);
        Method iteratorMethod = setKlass.lookupMethod(
                meta.getNames().getOrCreate("iterator"),
                context.getSignatures().lookupValidSignature("()Ljava/util/Iterator;"));
        ObjectKlass iterKlass = loadBootKlass("java.util.Iterator", context, meta);
        Method hasNext = iterKlass.lookupMethod(
                meta.getNames().getOrCreate("hasNext"),
                context.getSignatures().lookupValidSignature("()Z"));
        Method next = iterKlass.lookupMethod(
                meta.getNames().getOrCreate("next"),
                context.getSignatures().lookupValidSignature("()Ljava/lang/Object;"));
        ObjectKlass permKlass = loadBootKlass("java.nio.file.attribute.PosixFilePermission", context, meta);
        Method nameMethod = permKlass.lookupMethod(
                meta.getNames().getOrCreate("name"),
                context.getSignatures().lookupValidSignature("()Ljava/lang/String;"));
        EnumSet<PosixFilePermission> result = EnumSet.noneOf(PosixFilePermission.class);
        StaticObject it = (StaticObject) iteratorMethod.invokeDirectInterface(guestPerms);
        while ((Boolean) hasNext.invokeDirectInterface(it)) {
            StaticObject elem = Checks.nullCheck((StaticObject) next.invokeDirectInterface(it), context);
            String permName = meta.toHostString((StaticObject) nameMethod.invokeDirectVirtual(elem));
            result.add(PosixFilePermission.valueOf(permName));
        }
        return result;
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
                    "POSIX_VIEW_UNSUPPORTED_RUNTIME: requires Linux x86_64 "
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
