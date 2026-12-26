package org.espressh.runtime;

import java.util.List;
import org.graalvm.polyglot.Engine;

/**
 * Isolated Espresso engine factory. Loaded only after {@link EspressoRuntime#isAvailable()} confirms
 * the optional Espresso language JARs are present on the classpath.
 */
final class EspressoEngineFactory {
  private EspressoEngineFactory() {}

  static Engine build() {
    var factories =
        com.oracle.truffle.espresso.substitutions.SubstitutionCollector.getInstances(
            com.oracle.truffle.espresso.substitutions.JavaSubstitution.Factory.class);
    if (!factories.containsAll(
        List.of(
            org.espressh.runtime.substitutions.EnvSubstitution.NAMED,
            org.espressh.runtime.substitutions.EnvSubstitution.ALL,
            org.espressh.runtime.substitutions.ProcessHandleSubstitution.CURRENT,
            org.espressh.runtime.substitutions.ProcessHandleSubstitution.OF,
            org.espressh.runtime.substitutions.ProcessHandleSubstitution.ALL,
            org.espressh.runtime.substitutions.HostProcessSubstitution.START,
            org.espressh.runtime.substitutions.ChannelInputSubstitution.READ_ALL_BYTES,
            org.espressh.runtime.substitutions.FileSystemSubstitution.EXCLUSIVE_CREATE,
            org.espressh.runtime.substitutions.NioAccessSubstitution.CHECK_ACCESS,
            org.espressh.runtime.substitutions.CanonicalizeSubstitution.CANONICALIZE,
            org.espressh.runtime.substitutions.ManagementSubstitution.MEMORY_USAGE,
            org.espressh.runtime.substitutions.ManagementSubstitution.GC_COLLECTION_TIME,
            org.espressh.runtime.substitutions.ManagementSubstitution.GC_COLLECTION_COUNT,
            org.espressh.runtime.substitutions.UnixIdentitySubstitution.UNIX_INFO,
            org.espressh.runtime.substitutions.RuntimeMemorySubstitution.TOTAL_MEMORY,
            org.espressh.runtime.substitutions.RuntimeMemorySubstitution.FREE_MEMORY,
            org.espressh.runtime.substitutions.RuntimeMemorySubstitution.GC,
            org.espressh.runtime.substitutions.SerializationSubstitution.INIT_NATIVE,
            org.espressh.runtime.substitutions.SerializationSubstitution.HAS_STATIC_INITIALIZER,
            org.espressh.runtime.substitutions.FileLengthSubstitution.GET_LENGTH,
            org.espressh.runtime.substitutions.GuestBufferTransferSubstitution.MAX_DIRECT_TRANSFER_SIZE,
            org.espressh.runtime.substitutions.GuestBufferTransferSubstitution.TRANSFER_TO,
            org.espressh.runtime.substitutions.GuestBufferTransferSubstitution.TRANSFER_FROM,
            org.espressh.runtime.substitutions.GuestBufferTransferSubstitution.PWRITE,
            org.espressh.runtime.substitutions.FileRenameSubstitution.RENAME,
            org.espressh.runtime.substitutions.FileLastModifiedSubstitution.SET_LAST_MODIFIED_TIME,
            org.espressh.runtime.substitutions.FilePosixPermissionsSubstitution.SET_POSIX_FILE_PERMISSIONS,
            org.espressh.runtime.substitutions.FilePosixPermissionsSubstitution.GET_POSIX_FILE_PERMISSIONS,
            org.espressh.runtime.substitutions.RandomAccessFileReadSubstitution.READ0,
            org.espressh.runtime.substitutions.RandomAccessFileReadSubstitution.GET_FILE_POINTER,
            org.espressh.runtime.substitutions.RandomAccessFileReadSubstitution.WRITE0,
            org.espressh.runtime.substitutions.RandomAccessFileReadSubstitution.WRITE_BYTES0,
            org.espressh.runtime.substitutions.FileInputSkipSubstitution.SKIP,
            org.espressh.runtime.substitutions.FileInputRegularSubstitution.IS_REGULAR_FILE,
            org.espressh.runtime.substitutions.FileInputOpenSubstitution.OPEN0,
            org.espressh.runtime.substitutions.FileChannelForceSubstitution.FORCE0,
            org.espressh.runtime.substitutions.FileSetReadOnlySubstitution.SET_READ_ONLY,
            org.espressh.runtime.substitutions.PosixFileAttributeViewSubstitution.GET_VIEW,
            org.espressh.runtime.substitutions.PosixFileAttributeViewSubstitution.READ_ATTRS,
            org.espressh.runtime.substitutions.ConsoleTtySubstitution.TTY_STATUS,
            org.espressh.runtime.substitutions.awt.AwtFactorySubstitution.ENVIRONMENT,
            org.espressh.runtime.substitutions.awt.AwtFactorySubstitution.TOOLKIT,
            org.espressh.runtime.substitutions.awt.AwtFontSubstitution.COMPONENT,
            org.espressh.runtime.substitutions.awt.AwtSwingFontSubstitution.FACTORY,
            org.espressh.runtime.substitutions.awt.AwtFontSubstitution.GRAPHICS,
            org.espressh.runtime.substitutions.awt.AwtFontSubstitution.GRAPHICS_DEFAULT,
            org.espressh.runtime.substitutions.awt.AwtFocusSubstitution.FACTORY,
            org.espressh.runtime.substitutions.awt.AwtImageGraphicsSubstitution.FACTORY,
            org.espressh.runtime.substitutions.awt.AwtComponentFactorySubstitution.FACTORY,
            org.espressh.runtime.substitutions.awt.AwtInputContextSubstitution.FACTORY,
            org.espressh.runtime.substitutions.awt.UnsupportedFontSubstitution.FACTORY)))
      throw new IllegalStateException(
          "Missing pinned Espresso substitutions: truffleshell.jar must precede Espresso dependency"
              + " JARs on the Host classpath");
    if (!factories.containsAll(
        java.util.Arrays.asList(org.espressh.runtime.substitutions.awt.AwtTextSubstitution.FACTORIES)))
      throw new IllegalStateException("Missing Guest AWT text substitutions");
    var builder = Engine.newBuilder("java").option("engine.WarnInterpreterOnly", "false");
    if (System.getProperty("polyglot.log.file") == null) {
      // Runtime diagnostics belong to the Host, not a Guest's terminal stderr.
      // Engine close must not close the borrowed Host stream.
      builder.logHandler(
          new java.io.FilterOutputStream(System.err) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
              out.write(bytes, offset, length);
            }

            @Override
            public void close() throws java.io.IOException {
              flush();
            }
          });
    }
    return builder.build();
  }

  static void beginEnv(EnvironmentState state) {
    org.espressh.runtime.substitutions.EnvSubstitution.begin(state);
  }

  static void endEnv() {
    org.espressh.runtime.substitutions.EnvSubstitution.end();
  }
}
