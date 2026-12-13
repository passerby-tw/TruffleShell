package org.espressh.runtime;

import static org.espressh.runtime.ExecutionTiming.Phase.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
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
 * Optional managed Espresso (Guest Java) runtime ({@code jvk-espresso}) implementing {@link
 * JvpRuntime}. Has no direct bytecode references to Espresso internals so TruffleShell runs cleanly
 * without Espresso JARs installed; loads {@link EspressoEngineFactory} and {@link GuestClasspath}
 * on demand only when a Java JVP is launched.
 */
final class EspressoRuntime implements JvpRuntime {
  static final String JAVA = "java";

  record Entry(
      String mainClass, List<String> arguments, List<Path> classpath, List<String> addOpens) {}

  record PreparedEntry(Value guestClass, Value guestArray, Value cooperativeDispatcher) {}

  private final Path bootstrapClasspath;
  private GuestClasspath guestClasspath;
  private Engine engine;
  private boolean closed;

  EspressoRuntime(Path bootstrapClasspath) {
    this.bootstrapClasspath = Objects.requireNonNull(bootstrapClasspath).toAbsolutePath();
  }

  static boolean isAvailable() {
    try (Engine probe =
        Engine.newBuilder()
            .useSystemProperties(false)
            .option("engine.WarnInterpreterOnly", "false")
            .build()) {
      return probe.getLanguages().containsKey(JAVA);
    } catch (RuntimeException | LinkageError unavailable) {
      return false;
    }
  }

  @Override
  public String id() {
    return JAVA;
  }

  @Override
  public synchronized Engine engine() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Espresso runtime is closed");
    if (engine == null) {
      if (!isAvailable()) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE, "Espresso (Java) runtime is not installed");
      }
      try {
        engine = EspressoEngineFactory.build();
      } catch (LinkageError unavailable) {
        throw new KernelException(
            ErrorCode.COMMAND_NOT_AVAILABLE,
            "Espresso (Java) runtime is not installed",
            unavailable);
      }
    }
    return engine;
  }

  synchronized Engine engineIfInitialized() {
    return engine;
  }

  private synchronized GuestClasspath guestClasspath() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Espresso runtime is closed");
    if (guestClasspath == null) {
      guestClasspath = GuestClasspath.open(bootstrapClasspath);
    }
    return guestClasspath;
  }

  synchronized List<Path> distributionClasspath(List<Path> application) {
    if (guestClasspath != null) return guestClasspath.distributionSnapshot(application);
    return normalizePaths(application);
  }

  synchronized boolean sameDistribution(List<Path> parent, List<Path> child) {
    if (guestClasspath != null) {
      return guestClasspath
          .distributionSnapshot(parent)
          .equals(guestClasspath.applicationSnapshot(child));
    }
    return samePathList(parent, child);
  }

  synchronized boolean sameBootClasspath(List<Path> parent, List<Path> child) {
    if (guestClasspath != null) {
      return guestClasspath
              .applicationSnapshot(parent)
              .equals(guestClasspath.applicationSnapshot(child))
          || sameDistribution(parent, child);
    }
    return samePathList(parent, child);
  }

  private static List<Path> normalizePaths(List<Path> paths) {
    List<Path> result = new ArrayList<>(paths.size());
    for (Path p : paths) result.add(p.toAbsolutePath().normalize());
    return List.copyOf(result);
  }

  private static boolean samePathList(List<Path> a, List<Path> b) {
    if (a.size() != b.size()) return false;
    for (int i = 0; i < a.size(); i++) {
      Path pa = a.get(i).toAbsolutePath().normalize();
      Path pb = b.get(i).toAbsolutePath().normalize();
      if (pa.equals(pb)) continue;
      try {
        if (!Files.isSameFile(pa, pb)) return false;
      } catch (IOException unreadable) {
        return false;
      }
    }
    return true;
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
          DistributionJar.matches(jar, bootstrapClasspath)
              ? DistributionJar.entryPlan(jar)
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
    Engine espresso = engine();
    GuestClasspath cp = guestClasspath();
    timing.begin(CONTEXT_CONFIG);
    var builder =
        Context.newBuilder(JAVA)
            .engine(espresso)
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
                cp.project(
                        entry.classpath(), sys instanceof JvkProcessApi api && api.distributionRole())
                    .stream()
                    .map(Path::toString)
                    .collect(java.util.stream.Collectors.joining(File.pathSeparator)))
            // Parsing hint only; Host same-file checks remain the shell authority.
            .option("java.Properties.espressh.distribution", cp.distribution().toString())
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
      if (guestClasspath != null) {
        guestClasspath.close();
        guestClasspath = null;
      }
    }
  }
}
