# Espressh

A shell for Espresso. [Run multiple Java applications in a single JVM](https://bgplayground.blogspot.com/2026/11/run-multiple-java-applications-in.html).

<p align="left">
  <img src="https://github.com/user-attachments/assets/8e19fe51-0822-4998-9f1a-f164b174db4a"
       alt="espressh"
       width="240">
</p>

Espressh uses GraalVM Espresso to run Java applications and provides an interactive `esh` shell, managed processes, virtual terminals, and basic command utilities. JVK coordinates application startup, input and output, interruption, and shutdown within one host JVM.

**Run existing Java applications without changing their source, recompiling them, or adding a JVK API dependency.** Compatibility depends on the selected guest JDK and the Java APIs supported by Espresso.

Espressh supports optional Leyden AOT caching for Host startup. Guest standard output and error use direct Espresso interop for flush, with stream bytes carried by EspressoLibs. The optional GraalJS and GraalPy runtimes run JavaScript and Python as managed JVPs in the same Host JVM.

## How it works

- **JVK** manages processes, virtual terminals, and resource lifecycles.
- **JVP** is a managed logical process with its own language Context. Java JVPs use Espresso. A PID identifies each process within Espressh.
- **VTS** provides virtual terminals and manages frontend connections and foreground input.
- **JBox** supplies `init`, `esh`, and commands such as `ls`, `cat`, `ps`, and `top`.

Java applications run in separate JVPs. Some short JBox commands run sequentially in a persistent worker JVP owned by the shell, reducing Context startup overhead.

## Requirements

The build and runtime have been verified with:

| Component | Environment |
| --- | --- |
| Operating system | Linux x86_64 |
| Host JDK | GraalVM Community 25.5.5.0.3 (JDK 25.0.5.0.3) |
| Maven | 3.8.7 |
| Maven SDK (Espresso, Truffle, and Polyglot) | 25.5.5.0.3 |

Use a complete JDK and check which Java installation Maven uses:

```sh
java -version
mvn -version
```

The [root POM](pom.xml) pins the SDK version through `graalvm.version` and sets the Java compilation target through `maven.compiler.release` (17). Build and run the complete distribution with the JDK 25 environment above.

## Build

From the repository root:

```sh
mvn clean package
```

The first build needs network access to download Maven dependencies. Maven writes the executable to `runtime/target/espressh.jar`.

The default Java-only build packages Espressh, JBox, and their runtime dependencies in one executable JAR. **A JDK must still be installed.**

The [guest-bootstrap POM](guest-bootstrap/pom.xml) extracts the Guest Polyglot API from the pinned Espresso SDK for compilation. At runtime Espresso provides that API to each Guest Context. The [runtime POM](runtime/pom.xml) assembles the executable JAR.

Espressh prepares a small private Guest classpath in the host JVM's temporary directory, which must be writable. Espressh removes these temporary files after confirmed shutdown.

Stop any Espressh instance using the JAR before rebuilding it, or build in a separate directory to avoid replacing a running application's JAR.

## Start the shell

From the repository root:

```sh
java -jar runtime/target/espressh.jar
```

Startup creates JVK, runs `init`, and opens `esh` on the host console:

```text
esh> pwd
esh> ls
esh> echo hello
hello
esh> java -version
```

You can also copy the JAR to another directory and start it there:

```sh
java -jar espressh.jar
```

### Optional Host startup cache

Use the Host JDK's Leyden AOT cache to reuse class linking and method profiles from a training run. Run the commands below in the Host shell, from the repository root. During training, run representative commands and Java applications in `esh`, then enter `exit` and confirm shutdown so the JVM can write the cache.

```sh
java --add-modules=jdk.internal.vm.ci -Xmx3g \
  -XX:AOTCacheOutput=runtime/target/espressh.aot \
  -jar runtime/target/espressh.jar
```

Start Espressh with the resulting cache.

```sh
java --add-modules=jdk.internal.vm.ci -Xmx3g \
  -XX:AOTMode=on -XX:AOTCache=runtime/target/espressh.aot -Xlog:aot \
  -jar runtime/target/espressh.jar
```

Check the startup log for `Using AOT-linked classes: true`. Keep `--add-modules=jdk.internal.vm.ci` in both commands for the GraalVM build listed above. Use the same Host JDK build, JAR, and JVM settings for both runs. Train again after rebuilding the JAR or upgrading the Host JDK. Each new Java Guest still initializes its own Espresso Context.

For an optional runtime distribution, use `dist/target/espressh/espressh.jar`
in both commands. Keep the same sibling `lib/` contents and boot arguments
for training and startup, and use a separate cache for each configuration.

## Optional Python runtime

On Linux x86_64 with GraalVM Community JDK 25.0.5.0.3, build the optional
GraalPy distribution from the repository root with `-Ppython` (or `-Pall` to
bundle all available optional runtimes):

```sh
mvn -Ppython clean package
java -jar dist/target/espressh/espressh.jar
```

From `esh`, use `python` for the REPL, `python --version`,
`python -c 'print("hello")'`, or `python script.py arg`.
Ctrl-C interrupts the current REPL input or evaluation and keeps the REPL open.
In a script, an uncaught `KeyboardInterrupt` exits the Python invocation with
status 130. Python commands run in the foreground only (no `&` or `runat`);
`--version`, `-c`, and scripts support output redirection, while the REPL does
not.

`dist/target/espressh/` pairs the same executable JAR produced by the build in
`runtime/target/` with a sibling `lib/` directory containing the matching
GraalPy dependencies. The manifest's `Class-Path` lists individual JAR paths
relative to `espressh.jar`, so startup works from any working directory.
Place the listed dependencies beside the JAR in `lib/` and keep the directory
with the JAR when moving the distribution. The JVM skips missing entries and
only considers the paths listed in the manifest.

In a Python-enabled session, running `java /path/to/espressh.jar` from `esh`
starts a nested shell. Commands such as `python --version` and
`python -c 'print("hello")'` use the Python runtime available to the current JVK.

Python runs in a managed JVP with its own on-demand GraalPy Engine and Context.
To mount an existing pure-Python 3.13 virtual environment prepared outside
Espressh, export `VIRTUAL_ENV` in `esh` before running `python` (clear it with
`export VIRTUAL_ENV=` to return to the base stdlib environment):

```text
esh> export VIRTUAL_ENV=/path/to/venv
esh> python script.py
esh> export VIRTUAL_ENV=
```

JVK resolves `VIRTUAL_ENV` against the shell's working directory and validates
`pyvenv.cfg` (Python 3.13, `include-system-site-packages` must not be `true`)
and `lib/python3.13/site-packages` before launching the Python Context. User
site-packages (`~/.local`) remain disabled, and `.pth` / `sitecustomize.py`
initialization runs under the same no-native, no-process Context policy.
Native extensions, `pip`, venv creation, and `subprocess` launch remain outside
this release's Python scope. The default `mvn package` and
`java -jar runtime/target/espressh.jar` entry remain the Java-only distribution.

## Optional JavaScript runtime

On the verified JDK 25 setup above, build the GraalJS distribution:

```sh
mvn -Pjs clean package
```

Use `-Pall` to include GraalJS, GraalPy, and GraalWasm. Keep
`truffleshell.jar` and its sibling `lib/` directory together when moving the
distribution.

### Start the shell

Start with `js:init` to run the bundled JavaScript init and shell:

```sh
java -jar dist/target/truffleshell/truffleshell.jar js:init
```

The JavaScript shell reaches the `tsh>` prompt before initializing Espresso.
JVK starts Espresso on demand when you run a Java command.

### Run JavaScript commands

Either shell can run JavaScript directly:

```text
tsh> js -e 'print("hello")' > hello.txt
tsh> js script.js first second
```

Each command runs in a foreground JVP with its own GraalJS Context. Script
arguments are available as `arguments`. Ctrl-C cancels the foreground JVP.
JavaScript runs without Host class access, native access, subprocess creation,
or guest filesystem access. The shell resolves the entry file from its working
directory and can redirect standard output and error. Interactive REPL and
background execution are outside this release's JavaScript scope.

## Optional WebAssembly runtime and coreutils

Build with GraalWasm and the JavaScript shell using `mvn -Pjs,wasm clean package`.
The `wasm` and `all` profiles bundle the WASI binary and MIT license for
[uutils coreutils 0.13.0](https://github.com/uutils/coreutils/releases/tag/0.13.0)
under `dist/target/truffleshell/share/wasm/`.
Maven downloads and verifies the release archive during packaging, then caches
it in the local Maven repository for offline builds. To use an existing
archive, pass `-Dcoreutils.archive=/absolute/path/to/coreutils-0.13.0-wasm32-wasip1.tar.gz`.

```sh
cd dist/target/truffleshell
java -jar truffleshell.jar js:init
```

```text
tsh> wasm share/wasm/coreutils.wasm ls
tsh> wasm share/wasm/coreutils.wasm cat share/wasm/LICENSE
```

Keep `share/wasm/` with the distribution. GraalWasm starts when a Wasm command
runs.

## Docker

The [Dockerfile](Dockerfile) uses `ghcr.io/graalvm/jdk-community:25i5-25.0.5.0.3-ol9` for both stages through `GRAALVM_IMAGE`. By default the build stage runs `mvn -B -ntp package` for the Java-only image. Pass `MAVEN_PROFILES` to include optional runtimes in `/opt/truffleshell/lib/`. Profiles with Wasm also include coreutils in `/opt/truffleshell/share/wasm/`.

Build the Java-only image from the repository root:

```sh
docker build -t espressh .
```

Build with the optional Python runtime (or `MAVEN_PROFILES=all`):

```sh
docker build --build-arg MAVEN_PROFILES=python -t espressh:python .
```

Start an interactive session:

```sh
docker run --rm -it --init espressh
```

To access applications and files from the current host directory:

```sh
docker run --rm -it --init \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  espressh
```

The container starts `esh` in `/workspace`. It runs as the `espressh` user with UID 1000; mounted files need appropriate read/write permissions for that user. Use `exit` and confirm shutdown to end the session.

To use Leyden in the container, train with the same image you will run and store the cache under a writable bind mount such as `/workspace`. Override the entrypoint with `--entrypoint java` and pass the training or startup flags before `-jar /opt/espressh/espressh.jar`. Use the same container cache path in both runs.

This image provides the CLI. GUI display forwarding is not configured. Use `-it` for an interactive terminal. Piped stdin reaches EOF after its queued bytes are read.

## Run Java applications

Enter an executable JAR's path directly:

```text
esh> /path/to/application.jar
```

Or use the explicit `java` launcher syntax:

```text
esh> java /path/to/application.jar
esh> java -jar /path/to/application.jar
esh> java -cp /path/to/classes com.example.Main
```

`java` is a **launcher keyword** recognized by `esh`. Espressh parses the launch arguments and asks JVK to execute the application in an Espresso JVP. All three JAR forms use the same managed launch mechanism; when `-jar` is omitted, the `.jar` extension identifies the entry as a JAR. Use `java` with a fully qualified class name to launch a class main method.

Relative paths resolve against the shell's working directory, which you can change with `cd`. File operations use the host filesystem with the current OS user's permissions.

### Select a guest JDK

The default guest JDK comes from the running host JVM's actual `java.home`. To select another compatible, complete JDK for one invocation:

```text
esh> java --java.JavaHome=/path/to/jdk -version
esh> java --java.JavaHome=/path/to/jdk -jar /path/to/application.jar
```

This selects the new process's guest JDK. It does not change the host JVM, the Espresso implementation, or the current shell's runtime.

## Use JDK tools directly

Espressh integrates `javac`, `javap`, `jar`, and `javadoc`. Enter their names directly in `esh`; each tool runs in a managed JVP through the selected guest JDK's `java.util.spi.ToolProvider`.

For example, with a `Hello.java` file containing a main method in the working directory:

```text
esh> javac -d out Hello.java
esh> java -cp out Hello
esh> javap -classpath out Hello
esh> jar --create --file hello.jar --main-class Hello -C out .
esh> hello.jar
esh> javadoc -d api Hello.java
```

The guest JDK's tool implementation handles tool arguments. Support depends on that JDK and Espresso compatibility:

- The selected guest JDK must include the tool and its ToolProvider. Otherwise, the tool is reported as unavailable.
- JVM options handled by standalone tool launchers, such as `-J...`, are unsupported. They do not configure the host JVM or guest Context.
- Only the four tools above are integrated. Commands such as `jps`, `jcmd`, and `jlink` are not integrated.
- Annotation processors, compiler plugins, and doclets run in the guest with the same API and permission limits. Features requiring unsupported native APIs or host process creation cannot be used.

## One JAR, two entry points

Running `java -jar espressh.jar` on the host JVM starts JVK. Running the same JAR inside Espressh starts a nested `esh`:

```text
esh> java runtime/target/espressh.jar
esh> exit
esh>
```

This example assumes startup from the repository root. If you started a copied `espressh.jar`, use `java espressh.jar` instead.

The nested entry must reference the **same physical JAR** used to start the current instance. It accepts no additional application arguments, background execution, or redirection. You can also enter `esh` directly to start a nested shell. Its `exit` command returns to the parent shell.

Unread input stays in the terminal queue when the foreground changes. Each `esh` reads one command line at a time, so a nested shell can read the remaining lines from the same input stream.

## Commands

| Command | Purpose |
| --- | --- |
| `pwd`, `cd <directory>` | Show or change the working directory |
| `ls`, `ls -l` | List files |
| `cat <file>` | Print file contents |
| `ps` | List currently active managed processes |
| `top` | Refresh the process view every two seconds; enter `q` followed by Enter to leave |
| `top -b -n 1` | Print one process snapshot |
| `kill <PID>` | Stop a managed process |
| `runat --list` | List available guest runtime selections |
| `exit` | Leave the current shell |
| `shutdown` | Request coordinated shutdown of Espressh and all managed programs |

### Background execution and output redirection

Run an application in the background with `&`:

```text
esh> java -jar /path/to/application.jar &
esh> ps
```

Background processes retain the original terminal's stdout and stderr but do not acquire terminal stdin or foreground ownership. Reads from stdin return EOF. Use `ps` to find a PID, then `kill <PID>` to stop it.

Redirect output with:

```text
esh> java -jar /path/to/application.jar > output.txt 2> error.txt
esh> echo hello >> output.txt
```

Supported operators are `>`, `1>`, and `>>` for stdout, and `2>` and `2>>` for stderr. Shell builtins and lifecycle commands do not support redirection. Host engine logs are independent of guest stderr redirection.

## Exit and shutdown

In a nested shell, `exit` ends that shell and returns to its parent.

In the host console's root shell, `exit` asks:

```text
Shut down Espressh and stop all running programs? [Y/n]
```

Enter `Y` or press Enter to coordinate shutdown of all JVPs and exit Espressh. Enter `N` to keep the current shell running. The `shutdown` command submits a system-wide shutdown request directly.

## Current limitations

- Espressh uses EspressoLibs in no-native mode. Some Java native APIs are not yet supported, and guests cannot create host processes.
- The verified configuration above covers the command-line runtime. The version-gated AWT, Unix identity, Console TTY, and selected file operation adapters require their original Espresso 25.4.4.1.1 and Guest JDK 25.0.4.1.1 combination.
- There is no host shell or native command fallback. `esh` does not implement Bash compatibility.
- Pipes, stdin redirection, `2>&1`, `jobs` / `fg` / `bg`, `kill -9`, and arbitrary JVM options are unsupported.
- JVPs share the host JVM's heap and GC. Per-JVP CPU and memory usage is currently unavailable. Espressh does not provide hard resource isolation or a security sandbox for untrusted code.
- Compatibility with other platforms and JDK combinations has not been fully verified.

## Source layout

| Module | Contents |
| --- | --- |
| [jvk-api](jvk-api/) | Public Java API and VTS interfaces for applications |
| [core](core/) | Processes, VTS, runtime policy, and lifecycle management |
| [guest-bootstrap](guest-bootstrap/) | Guest API provider, IO, and AWT adapters |
| [jbox](jbox/) | `init`, `esh`, and command utilities |
| [runtime](runtime/) | Host entry point, Espresso/GraalPy integration, and `espressh.jar` packaging |
| [dist](dist/) | Optional distributions (`-Pjs`, `-Ppython`, `-Pwasm`, `-Pall`) pairing `truffleshell.jar` with `lib/` and bundling coreutils in Wasm builds |

Only applications that explicitly use JVK features, such as requesting a VTS virtual terminal, need `jvk-api`. Ordinary Java applications have no such dependency. Use Maven `provided` scope when depending on the API. Espressh supplies the API and provider at runtime; applications should not bundle JVK or Espresso implementations.
