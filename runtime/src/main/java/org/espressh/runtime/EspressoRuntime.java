package org.espressh.runtime;

import static org.espressh.runtime.ExecutionTiming.Phase.*;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.espressh.core.ErrorCode;
import org.espressh.core.JarEntryPlan;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.RuntimeProfile;
import org.espressh.runtime.graphics.HostGraphicsService;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotAccess;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

/**
 * Managed Espresso (Guest Java) runtime ({@code jvk-espresso}) implementing {@link JvpRuntime}.
 * Lazily initializes the pinned Espresso {@link Engine} only when a Java JVP is launched, owning
 * substitution verification, {@link GuestClasspath} projection, Java entry resolution, and Guest
 * {@code IoBootstrap} initialization.
 */
final class EspressoRuntime implements JvpRuntime {
  static final String JAVA = "java";

  record Entry(
      String mainClass, List<String> arguments, List<Path> classpath, List<String> addOpens) {}

  record PreparedEntry(Value guestClass, Value guestArray, Value cooperativeDispatcher) {}

  private final GuestClasspath guestClasspath;
  private Engine engine;
  private boolean closed;

  EspressoRuntime(Path bootstrapClasspath) {
    this.guestClasspath = GuestClasspath.open(Objects.requireNonNull(bootstrapClasspath));
  }

  @Override
  public String id() {
    return JAVA;
  }

  @Override
  public synchronized Engine engine() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Espresso runtime is closed");
    if (engine == null) engine = newEngine();
    return engine;
  }

  synchronized Engine engineIfInitialized() {
    return engine;
  }

  List<Path> distributionClasspath(List<Path> application) {
    return guestClasspath.distributionSnapshot(application);
  }

  boolean sameDistribution(List<Path> parent, List<Path> child) {
    return distributionClasspath(parent).equals(guestClasspath.applicationSnapshot(child));
  }

  boolean sameBootClasspath(List<Path> parent, List<Path> child) {
    return guestClasspath.applicationSnapshot(parent).equals(guestClasspath.applicationSnapshot(child))
        || sameDistribution(parent, child);
  }

  Entry resolve(LaunchRequest request) {
    List<String> words = new ArrayList<>(request.argv());
    List<Path> cp = request.classpath();
    List<String> addOpens = List.of();
    String main;
    if (words.get(0).equals("-version")) {
      if (words.size() != 1)
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "-version does not accept an application or arguments");
      return new Entry("org.espressh.bootstrap.JavaVersionMain", List.of(), List.of(), List.of());
    } else if (java.util.Set.of("javac", "javap", "jar", "javadoc").contains(words.get(0))) {
      main = "org.espressh.bootstrap.JdkToolMain";
      // Guest bootstrap is prepended separately to every Context classpath.
      return new Entry(main, List.copyOf(words), cp, List.of());
    } else if (words.get(0).equals("-jar")) {
      if (words.size() < 2) throw new KernelException(ErrorCode.ENTRY_NOT_FOUND, "Missing JAR");
      words.remove(0);
      Path jar = request.cwd().resolve(words.remove(0));
      JarEntryPlan plan =
          PackagedShell.isDistributionJar(jar, guestClasspath.distribution())
              ? PackagedShell.distributionPlan(jar)
              : JarEntryPlan.read(jar);
      main = plan.mainClass();
      cp = plan.classpath();
      addOpens = plan.addOpens();
    } else {
      main = words.remove(0);
      int colon = main.indexOf(':');
      if (colon > 0) {
        words.add(0, main.substring(colon + 1));
        main = main.substring(0, colon);
      }
      if (main.startsWith("-")
          || !main.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}.]*"))
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Unsupported managed Java entry");
    }
    if (cp.isEmpty())
      throw new KernelException(ErrorCode.ENTRY_NOT_FOUND, "Empty managed classpath");
    return new Entry(main, List.copyOf(words), cp, addOpens);
  }

  Context buildContext(
      LaunchRequest request,
      Entry entry,
      RuntimeProfile profile,
      ProcessIo io,
      Object sys,
      ExecutionTiming timing) {
    timing.begin(CONTEXT_CONFIG);
    var builder =
        Context.newBuilder(JAVA)
            .engine(engine())
            .allowExperimentalOptions(true)
            .allowIO(IOAccess.ALL)
            .allowCreateThread(true)
            .allowNativeAccess(false)
            .allowCreateProcess(false)
            .allowHostAccess(HostAccess.EXPLICIT)
            .useSystemExit(false)
            .allowHostClassLookup(name -> false)
            .allowValueSharing(false)
            .allowPolyglotAccess(PolyglotAccess.ALL)
            .allowEnvironmentAccess(EnvironmentAccess.NONE)
            .environment(request.environment())
            .currentWorkingDirectory(request.cwd())
            .in(io.in())
            .out(io.out())
            .err(io.err())
            .option("java.JavaHome", profile.javaHome().toString())
            .option(
                "java.Classpath",
                guestClasspath
                    .project(
                        entry.classpath(), sys instanceof JvkProcessApi api && api.distributionRole())
                    .stream()
                    .map(Path::toString)
                    .collect(java.util.stream.Collectors.joining(File.pathSeparator)))
            // Parsing hint only; Host same-file checks remain the shell authority.
            .option(
                "java.Properties.espressh.distribution", guestClasspath.distribution().toString())
            .option("java.Properties.user.dir", request.cwd().toString())
            // Display ownership belongs to the Host graphics backend, not Guest DISPLAY.
            .option(
                "java.Properties.java.awt.headless",
                Boolean.toString(java.awt.GraphicsEnvironment.isHeadless()))
            .option(
                "java.Properties.espressh.input.trace",
                Boolean.toString(Boolean.getBoolean("espressh.input.trace")))
            .option("java.Properties.espressh.runtime", request.runtimeId())
            .option("java.Polyglot", "true")
            .option("java.ExitHost", "false");
    // Manifest requests belong only to this JAR entry, never the Engine or inherited profile.
    // Espresso's list option uses the platform path separator rather than commas.
    if (!entry.addOpens().isEmpty())
      builder.option("java.AddOpens", String.join(File.pathSeparator, entry.addOpens()));
    timing.begin(CONTEXT_BUILD);
    return builder.build();
  }

  PreparedEntry initializeAndResolveEntry(
      Context created,
      Entry entry,
      Object sys,
      HostGraphicsService graphics,
      ProcessIo io,
      boolean appletWorker,
      ExecutionTiming timing,
      java.util.function.Consumer<Boolean> initializingFlag) {
    timing.begin(HOST_BINDINGS);
    created.getPolyglotBindings().putMember("sys", sys);
    created.getPolyglotBindings().putMember("jvk_graphics", graphics);
    created.getPolyglotBindings().putMember("process_stdout", new IoEndpoint(io.out()));
    created.getPolyglotBindings().putMember("process_stderr", new IoEndpoint(io.err()));
    timing.begin(JAVA_INITIALIZE);
    initializingFlag.accept(true);
    created.initialize(JAVA);
    initializingFlag.accept(false);
    // Associate this Context before applet class initialization; owned threads use the same state.
    timing.begin(ENV_LINK);
    created.getBindings(JAVA).getMember("java.lang.System").invokeMember("getenv");
    timing.begin(BOOTSTRAP_LOOKUP);
    Value bootstrap = created.getBindings(JAVA).getMember("org.espressh.bootstrap.IoBootstrap");
    if (bootstrap == null || !bootstrap.canInvokeMember("install"))
      throw new KernelException(ErrorCode.START_FAILED, "Missing trusted IO bootstrap");
    timing.begin(BOOTSTRAP_INSTALL);
    bootstrap.invokeMember("install");
    timing.begin(APP_LOOKUP);
    Value guestClass = created.getBindings(JAVA).getMember(entry.mainClass());
    if (guestClass == null || !guestClass.canInvokeMember(appletWorker ? "runApplet" : "main"))
      throw new KernelException(ErrorCode.ENTRY_NOT_FOUND, "Missing main: " + entry.mainClass());
    timing.begin(ARGV_SETUP);
    Value guestArray =
        created
            .getBindings(JAVA)
            .getMember("[Ljava.lang.String;")
            .newInstance(entry.arguments().size());
    for (int i = 0; i < entry.arguments().size(); i++)
      guestArray.setArrayElement(i, entry.arguments().get(i));
    Value cooperativeDispatcher = null;
    if (appletWorker
        && guestClass.canInvokeMember("beginApplet")
        && guestClass.canInvokeMember("interruptApplet")
        && guestClass.canInvokeMember("endApplet")) {
      cooperativeDispatcher = guestClass;
    }
    return new PreparedEntry(guestClass, guestArray, cooperativeDispatcher);
  }

  private static Engine newEngine() {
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
            org.espressh.runtime.substitutions.FileInputSkipSubstitution.SKIP,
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
          "Missing pinned Espresso substitutions: espressh-runtime must precede Espresso dependency"
              + " JARs on the Host classpath");
    if (!factories.containsAll(
        java.util.Arrays.asList(org.espressh.runtime.substitutions.awt.AwtTextSubstitution.FACTORIES)))
      throw new IllegalStateException("Missing Guest AWT text substitutions");
    var builder = Engine.newBuilder(JAVA).option("engine.WarnInterpreterOnly", "false");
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

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    try {
      if (engine != null) {
        engine.close();
        engine = null;
      }
    } finally {
      guestClasspath.close();
    }
  }
}
