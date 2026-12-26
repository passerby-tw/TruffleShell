package org.espressh.runtime.substitutions;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.espresso.io.Checks;
import com.oracle.truffle.espresso.io.FDAccess;
import com.oracle.truffle.espresso.io.Throw;
import com.oracle.truffle.espresso.io.TruffleIO;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.JavaSubstitution;
import com.oracle.truffle.espresso.substitutions.LanguageFilter;
import org.graalvm.polyglot.Context;

/** RandomAccessFile read0/getFilePointer/write0/writeBytes0 through Espresso's TruffleIO. */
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
    public static final Factory WRITE0 = new Factory(
            "write0", "Ljava/io/RandomAccessFile;", "V",
            new String[]{"Ljava/io/RandomAccessFile;", "I"}, true,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new RandomAccessFileReadSubstitution(Mode.WRITE0));
    public static final Factory WRITE_BYTES0 = new Factory(
            "writeBytes0", "Ljava/io/RandomAccessFile;", "V",
            new String[]{"Ljava/io/RandomAccessFile;", "[B", "I", "I"}, true,
            LanguageFilter.AlwaysValid.INSTANCE, (byte) 0, null,
            () -> new RandomAccessFileReadSubstitution(Mode.WRITE_BYTES0));

    private enum Mode { READ0, GET_FILE_POINTER, WRITE0, WRITE_BYTES0 }

    private final Mode mode;
    private volatile EspressoContext verifiedContext;

    private RandomAccessFileReadSubstitution(Mode mode) {
        super(switch (mode) {
            case READ0 -> READ0;
            case GET_FILE_POINTER -> GET_FILE_POINTER;
            case WRITE0 -> WRITE0;
            case WRITE_BYTES0 -> WRITE_BYTES0;
        });
        this.mode = mode;
    }

    @Override public JavaSubstitution split() { return new RandomAccessFileReadSubstitution(mode); }

    @Override @TruffleBoundary public Object invoke(Object[] args) {
        var context = EspressoContext.get(null);
        requireRuntime(context);
        var self = Checks.nullCheck((StaticObject) args[0], context);
        var io = context.getTruffleIO();
        var fdAccess = FDAccess.forRandomAccessFile();
        return switch (mode) {
            case GET_FILE_POINTER -> io.position(self, fdAccess);
            case READ0 -> {
                byte[] buffer = new byte[1];
                int n = io.readBytes(self, fdAccess, buffer, 0, 1);
                yield n < 0 ? -1 : buffer[0] & 0xff;
            }
            case WRITE0 -> {
                byte[] buffer = new byte[]{(byte) ((Integer) args[1]).intValue()};
                writeAll(io, self, fdAccess, buffer, 0, 1, context);
                yield StaticObject.NULL;
            }
            case WRITE_BYTES0 -> {
                StaticObject guestBytes = Checks.nullCheck((StaticObject) args[1], context);
                byte[] buffer = guestBytes.unwrap(context.getLanguage());
                int offset = (Integer) args[2];
                int length = (Integer) args[3];
                writeAll(io, self, fdAccess, buffer, offset, length, context);
                yield StaticObject.NULL;
            }
        };
    }

    private static void writeAll(
            TruffleIO io,
            StaticObject self,
            FDAccess fdAccess,
            byte[] buffer,
            int offset,
            int length,
            EspressoContext context) {
        if (offset < 0 || length < 0 || offset > buffer.length - length) {
            throw context.getMeta().throwExceptionWithMessage(
                    context.getMeta().java_lang_IndexOutOfBoundsException,
                    "offset=" + offset + ", length=" + length + ", arrayLength=" + buffer.length);
        }
        int remaining = length;
        int pos = offset;
        while (remaining > 0) {
            int written = io.writeBytes(self, fdAccess, buffer, pos, remaining);
            if (written <= 0) {
                throw Throw.throwIOException("Short write: " + (length - remaining) + " of " + length, context);
            }
            pos += written;
            remaining -= written;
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
