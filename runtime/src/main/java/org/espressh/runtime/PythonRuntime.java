package org.espressh.runtime;

import java.io.FilterInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.io.ProcessHandler;

/**
 * Optional GraalPy runtime ({@code jvk-python}) implementing {@link JvpRuntime}. Execution,
 * cooperative {@code KeyboardInterrupt} delivery, foreground ownership, and cleanup remain bound to
 * the JVP.
 */
final class PythonRuntime implements JvpRuntime {
  static final String PYTHON = "python";
  static final String ENTRY = ":python";
  private static final Source ENTRY_SOURCE = Source.newBuilder(PYTHON, """
      def _espressh_entry(mode, source):
          import sys
          import __main__
          from traceback import print_exc
          from builtins import KeyboardInterrupt, SystemExit, BaseException
          main = vars(__main__)
          main.pop('_espressh_entry', None)
          try:
              if mode == "VERSION":
                  print("Python " + sys.version.split()[0])
              elif mode == "REPL":
                  import ast
                  from code import InteractiveConsole
                  compounds = (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef, ast.If,
                               ast.For, ast.AsyncFor, ast.While, ast.With, ast.AsyncWith,
                               ast.Try, ast.TryStar, ast.Match)

                  class Console(InteractiveConsole):
                      def push(self, line):
                          if line:
                              source = '\\n'.join([*self.buffer, line])
                              try:
                                  statements = ast.parse(source).body
                              except (SyntaxError, ValueError, OverflowError):
                                  pass
                              else:
                                  # GraalPy may accept a complete suite without its final
                                  # blank line. Keep collecting the interactive suite.
                                  if len(statements) == 1 and isinstance(statements[0], compounds):
                                      self.buffer.append(line)
                                      return True
                          return super().push(line)

                  main["exit"] = main["quit"] = sys.exit
                  sys.path.insert(0, '')
                  Console(main, filename="<stdin>").interact(banner="", exitmsg="")
              elif mode == "COMMAND":
                  sys.path.insert(0, '')
                  exec(compile(source, "<string>", "exec"), main)
              else:
                  from os import path
                  from runpy import run_path
                  sys.path.insert(0, path.dirname(path.abspath(source)))
                  run_path(source, run_name="__main__")
              return 0
          except KeyboardInterrupt:
              print_exc()
              return 130
          except SystemExit as failure:
              value = failure.code
              if value is None:
                  return 0
              if isinstance(value, int):
                  return value & 255
              print(value, file=sys.stderr)
              return 1
          except BaseException:
              print_exc()
              return 1

      _espressh_entry
      """, "<espressh-python>").internal(true).buildLiteral();

  private Engine engine;
  private Launcher launcher;
  private boolean closed;

  @Override
  public String id() {
    return PYTHON;
  }

  @Override
  public synchronized Engine engine() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Python runtime is closed");
    if (!"Linux".equals(System.getProperty("os.name"))
        || !"amd64".equals(System.getProperty("os.arch"))
        || !"GraalVM Community".equals(System.getProperty("java.vendor"))
        || !"25.0.5.0.3".equals(System.getProperty("java.version")))
      throw new KernelException(
          ErrorCode.COMMAND_NOT_AVAILABLE,
          "Python requires Linux x86_64 and GraalVM Community JDK 25.0.5.0.3");
    if (engine == null) {
      try {
        engine = newEngine();
      } catch (KernelException unavailable) {
        throw unavailable;
      } catch (RuntimeException | LinkageError unavailable) {
        throw new KernelException(
            ErrorCode.START_FAILED, "Cannot load the Python runtime", unavailable);
      }
    }
    return engine;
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
      if (launcher != null) {
        try {
          launcher.close();
        } finally {
          launcher = null;
        }
      }
    }
  }

  synchronized Launch prepare(
      Invocation invocation,
      LongConsumer attachForeground,
      LongConsumer interruptInput,
      LongConsumer clearInterrupt) {
    Engine shared = engine();
    if (launcher == null) {
      launcher = Launcher.open();
    }
    Path executable =
        invocation.venv() != null ? invocation.venv().executable() : launcher.executable();
    return new Launch(shared, invocation, executable, attachForeground, interruptInput, clearInterrupt);
  }

  final class Launch implements JvpRuntime.Launch {
    private final Engine sharedEngine;
    private final Invocation invocation;
    private final Path executable;
    private final LongConsumer attachForeground;
    private final LongConsumer interruptInput;
    private final LongConsumer clearInterrupt;
    private Session session;
    private boolean interruptPending;
    private boolean aborted;

    Launch(
        Engine sharedEngine,
        Invocation invocation,
        Path executable,
        LongConsumer attachForeground,
        LongConsumer interruptInput,
        LongConsumer clearInterrupt) {
      this.sharedEngine = sharedEngine;
      this.invocation = invocation;
      this.executable = executable;
      this.attachForeground = attachForeground;
      this.interruptInput = interruptInput;
      this.clearInterrupt = clearInterrupt;
    }

    Invocation invocation() {
      return invocation;
    }

    @Override
    public LongConsumer attachForeground() {
      return attachForeground;
    }

    @Override
    public Context create(ProcessRecord process, ProcessIo io, Object sys) {
      ProcessHandler pythonProcesses =
          sys instanceof JvkProcessApi api ? api.pythonProcessHandler(executable) : null;
      return PythonRuntime.create(
          sharedEngine, invocation, process.request(), io, executable, pythonProcesses);
    }

    @Override
    public int run(Context context, ProcessRecord process, ProcessIo io, Object sys)
        throws IOException {
      var created =
          new Session(
              context,
              invocation,
              io,
              sys,
              () -> interruptInput.accept(process.pid()),
              () -> clearInterrupt.accept(process.pid()));
      boolean pending;
      synchronized (this) {
        if (aborted) return 130;
        session = created;
        pending = interruptPending;
      }
      if (pending) created.interrupt();
      try {
        return created.run();
      } finally {
        synchronized (this) {
          session = null;
        }
      }
    }

    @Override
    public Runnable interruptHook() {
      return () -> {
        Session active;
        synchronized (this) {
          if (aborted) return;
          active = session;
          if (active == null) {
            interruptPending = true;
            return;
          }
        }
        active.interrupt();
      };
    }

    @Override
    public synchronized void abort() {
      aborted = true;
    }
  }

  private static final String PYTHON_MINOR = "3.13";

  enum Mode { VERSION, REPL, COMMAND, SCRIPT }

  record Venv(Path root, Path executable) {}

  record Invocation(Mode mode, String source, List<String> argv, Venv venv) {}

  /** Provider-owned executable path marker so sys.executable is valid without a venv. Never executed by Host OS. */
  static final class Launcher implements AutoCloseable {
    private final Path directory;
    private final Path executable;

    private Launcher(Path directory, Path executable) {
      this.directory = directory;
      this.executable = executable;
    }

    static Launcher open() {
      Path dir = null;
      try {
        dir = Files.createTempDirectory("truffleshell-python-");
        Path bin = Files.createDirectory(dir.resolve("bin"));
        Path exe = bin.resolve("python");
        Files.writeString(exe, "#!/bin/false\n", StandardCharsets.UTF_8);
        if (!exe.toFile().setExecutable(true, false))
          throw new IOException("Cannot mark Python launcher executable: " + exe);
        return new Launcher(dir, exe.toAbsolutePath().normalize());
      } catch (IOException | RuntimeException failure) {
        if (dir != null) deleteQuietly(dir);
        throw new KernelException(
            ErrorCode.START_FAILED, "Cannot prepare managed Python launcher path", failure);
      }
    }

    Path executable() {
      return executable;
    }

    @Override
    public void close() {
      try {
        Files.deleteIfExists(executable);
        Files.deleteIfExists(executable.getParent());
        Files.deleteIfExists(directory);
      } catch (IOException failure) {
        throw new KernelException(
            ErrorCode.RESOURCE_CLOSED,
            "Cannot remove owned Python launcher directory: " + directory,
            failure);
      }
    }

    private static void deleteQuietly(Path dir) {
      try {
        Files.deleteIfExists(dir.resolve("bin").resolve("python"));
        Files.deleteIfExists(dir.resolve("bin"));
        Files.deleteIfExists(dir);
      } catch (IOException ignored) {
      }
    }
  }

  static Invocation parse(LaunchRequest request) {
    List<String> words = request.argv().subList(1, request.argv().size());
    Venv venv = resolveVenv(request);
    if (words.isEmpty()) {
      if (request.redirectsOutput()) throw invalid("Python REPL does not support output redirection");
      return new Invocation(Mode.REPL, "", List.of(""), venv);
    }
    String head = words.get(0);
    if (head.equals("--version")) {
      if (words.size() != 1) throw invalid("python --version does not take arguments");
      return new Invocation(Mode.VERSION, "", List.of(""), venv);
    }
    if (head.equals("-c")) {
      if (words.size() < 2) throw invalid("python -c requires code");
      var argv = new java.util.ArrayList<String>();
      argv.add("-c");
      argv.addAll(words.subList(2, words.size()));
      return new Invocation(Mode.COMMAND, words.get(1), List.copyOf(argv), venv);
    }
    if (head.startsWith("-") || !head.endsWith(".py"))
      throw invalid("Use python, python --version, python -c <code>, or python <script.py>");
    try { Path.of(head); }
    catch (InvalidPathException invalid) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid Python script path", invalid);
    }
    return new Invocation(Mode.SCRIPT, head, List.copyOf(words), venv);
  }

  private static Venv resolveVenv(LaunchRequest request) {
    String raw = request.environment().get("VIRTUAL_ENV");
    if (raw == null || raw.isEmpty()) return null;
    if (raw.isBlank() || raw.indexOf('\0') >= 0) throw invalid("Invalid VIRTUAL_ENV path");
    Path root;
    try {
      root = request.cwd().resolve(raw).toRealPath();
    } catch (InvalidPathException invalid) {
      throw invalid("Invalid VIRTUAL_ENV path: " + raw);
    } catch (IOException missing) {
      throw invalid("VIRTUAL_ENV directory not found: " + raw);
    }
    if (!Files.isDirectory(root)) throw invalid("VIRTUAL_ENV is not a directory: " + root);
    Path cfg = root.resolve("pyvenv.cfg");
    if (!Files.isRegularFile(cfg)) throw invalid("VIRTUAL_ENV is missing pyvenv.cfg: " + root);
    validatePyvenvCfg(cfg);
    Path sitePackages = root.resolve("lib").resolve("python" + PYTHON_MINOR).resolve("site-packages");
    if (!Files.isDirectory(sitePackages))
      throw invalid("VIRTUAL_ENV is missing lib/python" + PYTHON_MINOR + "/site-packages: " + root);
    Path bin = root.resolve("bin");
    Path executable = bin.resolve("python");
    if (Files.exists(bin.resolve("graalpy"), LinkOption.NOFOLLOW_LINKS))
      executable = bin.resolve("graalpy");
    else if (!Files.exists(executable, LinkOption.NOFOLLOW_LINKS)
        && Files.exists(bin.resolve("python3"), LinkOption.NOFOLLOW_LINKS))
      executable = bin.resolve("python3");
    return new Venv(root, executable);
  }

  private static void validatePyvenvCfg(Path cfg) {
    List<String> lines;
    try {
      lines = Files.readAllLines(cfg, StandardCharsets.UTF_8);
    } catch (IOException unreadable) {
      throw invalid("Cannot read pyvenv.cfg: " + cfg);
    }
    for (String line : lines) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) continue;
      int eq = line.indexOf('=');
      if (eq <= 0) throw invalid("Invalid pyvenv.cfg entry in " + cfg);
      String key = line.substring(0, eq).trim().toLowerCase(Locale.ROOT);
      String value = line.substring(eq + 1).trim();
      if (key.equals("include-system-site-packages")) {
        if ("true".equalsIgnoreCase(value))
          throw invalid("VIRTUAL_ENV with include-system-site-packages=true is unsupported");
        if (!"false".equalsIgnoreCase(value))
          throw invalid("Invalid include-system-site-packages in pyvenv.cfg: " + value);
      } else if (key.equals("version") || key.equals("version_info")) {
        if (!value.equals(PYTHON_MINOR) && !value.startsWith(PYTHON_MINOR + "."))
          throw invalid("Unsupported VIRTUAL_ENV Python version (requires " + PYTHON_MINOR + "): "
              + value);
      }
    }
  }

  private static KernelException invalid(String message) {
    return new KernelException(ErrorCode.CONFIG_ERROR, message);
  }

  static Engine newEngine() {
    Engine engine;
    try {
      engine = Engine.newBuilder(PYTHON).useSystemProperties(false).build();
    } catch (IllegalArgumentException missing) {
      throw new KernelException(ErrorCode.COMMAND_NOT_AVAILABLE,
          "Python runtime is not installed", missing);
    }
    try {
      if (!engine.getLanguages().containsKey(PYTHON))
        throw new KernelException(ErrorCode.COMMAND_NOT_AVAILABLE,
            "Python runtime is not installed");
      PythonInterruptInstrument.lookup(engine);
      return engine;
    } catch (RuntimeException | Error failure) {
      try { engine.close(); }
      catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  static Context create(
      Engine engine,
      Invocation invocation,
      LaunchRequest request,
      ProcessIo io,
      Path executable,
      ProcessHandler processHandler) {
    // The VT input queue also serves the parent shell after Python exits.
    var input = new FilterInputStream(io.in()) {
      @Override public int read(byte[] buffer, int offset, int length) throws IOException {
        return super.read(buffer, offset, Math.min(length, 1));
      }
      // Channels.newChannel otherwise loops over short reads while more input is available.
      @Override public int available() { return 0; }
      @Override public void close() {}
    };
    boolean mountVenv = invocation.venv() != null && invocation.mode() != Mode.VERSION;
    boolean allowSubprocess = processHandler != null && invocation.mode() != Mode.VERSION;
    var builder = Context.newBuilder(PYTHON)
        .engine(engine)
        .allowExperimentalOptions(true)
        .allowIO(IOAccess.ALL)
        .allowCreateThread(true)
        .allowNativeAccess(false)
        .allowCreateProcess(allowSubprocess)
        .allowHostAccess(HostAccess.EXPLICIT)
        .allowHostClassLoading(false)
        .allowHostClassLookup(name -> false)
        .allowValueSharing(false)
        .allowPolyglotAccess(PolyglotAccess.newBuilder().allowBindingsAccess(PYTHON).build())
        .allowEnvironmentAccess(EnvironmentAccess.NONE)
        .environment(request.environment())
        .currentWorkingDirectory(request.cwd())
        .useSystemExit(false)
        .arguments(PYTHON, invocation.argv().toArray(String[]::new))
        .in(input)
        .out(io.out())
        .err(io.err())
        .option("python.PosixModuleBackend", "java")
        .option("python.AllowSignalHandlers", "false")
        .option("python.IgnoreEnvironmentFlag", "true")
        .option("python.NoSiteFlag", Boolean.toString(!mountVenv))
        .option("python.NoUserSiteFlag", "true")
        .option("python.UnbufferedIO", "true")
        .option("python.StandardStreamEncoding", "utf-8")
        .option("python.TerminalIsInteractive", Boolean.toString(invocation.mode() == Mode.REPL));
    if (allowSubprocess) {
      builder.processHandler(processHandler);
    }
    if (executable != null) {
      builder.option("python.Executable", executable.toString());
    }
    if (mountVenv) {
      builder.option("python.ForceImportSite", "true");
    }
    return builder.build();
  }

  static final class Session {
    private final Context context;
    private final Invocation invocation;
    private final ProcessIo io;
    private final Object sys;
    private final Runnable interruptInput;
    private final Runnable clearInterrupt;
    private final PythonInterruptInstrument instrument;
    private PythonInterruptInstrument.Target target;
    private boolean pending;
    private boolean finished;
    private boolean interruptDelivered;

    Session(Context context, Invocation invocation, ProcessIo io, Object sys, Runnable interruptInput,
            Runnable clearInterrupt) {
      this.context = context;
      this.invocation = invocation;
      this.io = io;
      this.sys = sys;
      this.interruptInput = interruptInput;
      this.clearInterrupt = clearInterrupt;
      instrument = PythonInterruptInstrument.lookup(context.getEngine());
    }

    int run() throws IOException {
      context.enter();
      try {
        context.getPolyglotBindings().putMember("sys", sys);
        context.initialize(PYTHON);
        var entry = context.eval(ENTRY_SOURCE);
        synchronized (this) {
          target = instrument.target();
          if (pending) sendInterrupt(false);
        }
        return entry.execute(invocation.mode().name(), invocation.source()).asInt();
      } catch (PolyglotException failure) {
        // A queued Ctrl-C can arrive just before the Python launcher enters its try block.
        if (interruptDelivered && failure.isGuestException() && !failure.isInternalError()
            && !failure.isCancelled() && !failure.isExit()) {
          var guest = failure.getGuestObject();
          var type = guest == null ? null : guest.getMetaObject();
          if (type != null && type.getMetaSimpleName().equals("KeyboardInterrupt")) {
            io.err().write("KeyboardInterrupt\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            io.err().flush();
            return 130;
          }
        }
        throw failure;
      } finally {
        synchronized (this) {
          finished = true;
          target = null;
          pending = false;
          clearInterrupt.run();
        }
        context.leave();
      }
    }

    synchronized void interrupt() {
      if (finished || pending) return;
      pending = true;
      if (target != null) sendInterrupt(true);
    }

    private void sendInterrupt(boolean wakeInput) {
      instrument.interrupt(target, this::acknowledgeInterrupt);
      if (wakeInput) interruptInput.run();
    }

    private synchronized boolean acknowledgeInterrupt() {
      if (finished || !pending) return false;
      pending = false;
      interruptDelivered = true;
      clearInterrupt.run();
      return true;
    }
  }
}
