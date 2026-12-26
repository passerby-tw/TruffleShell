package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.espresso.io.Checks;
import com.oracle.truffle.espresso.io.Throw;
import com.oracle.truffle.espresso.io.TruffleIO;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.Channel;
import java.nio.channels.FileChannel;
import org.graalvm.polyglot.Context;

/**
 * Implements {@code sun.nio.ch.FileDispatcherImpl.force0(FileDescriptor, boolean)}
 * by resolving the original FD's Host {@link FileChannel} via Espresso's {@link TruffleIO}
 * and calling {@link FileChannel#force(boolean)}.
 */
public final class FileChannelForceSubstitution extends JavaSubstitution {
    public static final Factory FORCE0 = new Factory(
            "force0", "Lsun/nio/ch/FileDispatcherImpl;", "I",
            new String[]{"Ljava/io/FileDescriptor;", "Z"}, false,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            FileChannelForceSubstitution::new);

    private static final Method GET_FILE_CHANNEL = lookupGetFileChannel();
    private static final Field DECORATOR_DELEGATE = lookupDecoratorDelegate();

    private volatile EspressoContext verifiedContext;

    private FileChannelForceSubstitution() {
        super(FORCE0);
    }

    @Override
    public JavaSubstitution split() {
        return new FileChannelForceSubstitution();
    }

    @Override
    @TruffleBoundary
    public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        requireRuntime(context);
        StaticObject fdObj = Checks.nullCheck((StaticObject) args[0], context);
        boolean metaData = (Boolean) args[1];
        TruffleIO io = context.getTruffleIO();
        int fd = io.java_io_FileDescriptor_fd.getInt(fdObj);
        if (fd < 0) {
            throw Throw.throwIOException("Bad file descriptor", context);
        }
        Channel channel;
        try {
            channel = (Channel) GET_FILE_CHANNEL.invoke(io, fd);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot resolve TruffleIO channel for force0", e);
        }
        if (channel == null) {
            throw Throw.throwIOException("Bad file descriptor", context);
        }
        channel = unwrapDecorator(channel);
        if (!(channel instanceof FileChannel fileChannel)) {
            throw Throw.throwIOException(
                    "File descriptor is not a FileChannel: " + channel.getClass().getName(), context);
        }
        try {
            fileChannel.force(metaData);
            return 0;
        } catch (IOException e) {
            throw Throw.throwIOException(e, context);
        }
    }

    private static Channel unwrapDecorator(Channel channel) {
        if (DECORATOR_DELEGATE != null && DECORATOR_DELEGATE.getDeclaringClass().isInstance(channel)) {
            try {
                Object delegate = DECORATOR_DELEGATE.get(channel);
                if (delegate instanceof Channel unwrapped) {
                    return unwrapped;
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Cannot unwrap TruffleFile.FileChannelDecorator", e);
            }
        }
        return channel;
    }

    private static Field lookupDecoratorDelegate() {
        try {
            Class<?> decoratorClass = Class.forName("com.oracle.truffle.api.TruffleFile$FileChannelDecorator");
            Field field = decoratorClass.getDeclaredField("delegate");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static Method lookupGetFileChannel() {
        try {
            Method method = TruffleIO.class.getDeclaredMethod("getFileChannel", int.class);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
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
                    "FILE_FORCE_UNSUPPORTED_RUNTIME: requires Linux x86_64 "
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
