# TruffleShell

TruffleShell grew out of [Espressh](https://github.com/passerby-tw/espressh), a shell for Espresso. Read the story behind the move from JBox to TBox in [A Shell for Truffle, Running Polyglot Apps in One JVM](https://bgplayground.blogspot.com/2026/12/a-shell-for-truffle-running-polyglot.html).

<img width="240" height="240" alt="truffleshell-icon-round" src="https://github.com/user-attachments/assets/464c6f93-94f2-4675-9023-38e2f147b984" />

TruffleShell is a shell for Truffle. Run JavaScript, Java, Python, and WebAssembly programs as managed processes in one JVM from the same `tsh>` prompt.

Each Java Virtual Process (JVP) has its own language Context and logical PID. The Java Virtual Kernel (JVK) manages startup, I/O, cancellation, and shutdown. The Virtual Terminal Service (VTS) routes terminal input to the foreground process.

## Requirements

The CLI build and runtime were verified on Linux x86-64 with GraalVM Community 25.5.5.0.3 (JDK 25.0.5.0.3) and Maven 3.8.7. The Maven reactor pins the language SDKs and compiles project classes for Java 17. Use a complete JDK from the verified environment to build and run the distribution. [Maven configuration](pom.xml)

```sh
java -version
mvn -version
```

## Build and run

From the repository root, build and launch the shell. The first build downloads Maven dependencies.

```sh
mvn clean package
java -jar dist/target/truffleshell/truffleshell.jar
```

Maven packaging writes the executable to `dist/target/truffleshell/truffleshell.jar`. The default build activates `-Pall` and bundles GraalJS, GraalWasm with coreutils, Espresso, and GraalPy under `lib/` and `share/`. Shut down a running instance before replacing its JAR.

```text
tsh> pwd
tsh> echo hello
hello
tsh> js -e 'print("Hello from GraalJS")'
tsh> ps
tsh> runtime list
```

### Try three runtimes in one session

In a writable directory, use JavaScript to create a file, WebAssembly to sort it, and Python to read the result. The commands create or overwrite `fruit.txt` and `sorted.txt`.

```text
tsh> js -e 'print("pear"); print("apple"); print("pear")' > fruit.txt
tsh> sort fruit.txt > sorted.txt
tsh> python -c 'print(open("sorted.txt").read(), end="")'
apple
pear
pear
```

### How the shell starts

The default distribution includes all four runtimes and initializes each on demand. JVK starts PID 1 at `tbox:init`. GraalJS runs [init.js](runtime/src/main/resources/META-INF/truffleshell/tbox/init.js), which asks JVK to create a terminal and start [tsh.js](runtime/src/main/resources/META-INF/truffleshell/tbox/tsh.js) in a separate JVP. Both programs belong to TBox.

The `java` command that launches TruffleShell starts the host JVM. You can run the entire example above before starting a guest Java VM. Espresso initializes when you first launch a Java application or JDK tool at `tsh>`.

### Choose a smaller distribution

| Maven profile | Included in `dist/target/truffleshell/` |
| --- | --- |
| `-Pall` (default) | GraalJS, GraalWasm with coreutils, Espresso, and GraalPy |
| `-Pjs` | GraalJS (required to boot the default `tbox:init` / `tsh>` shell) |
| `-Pjava` | Espresso for Java applications and JDK tools |
| `-Ppython` | GraalPy for Python scripts and the REPL |
| `-Pwasm` | GraalWasm and the uutils WASI coreutils bundle |

Selecting individual runtime profiles deactivates the default `all` profile. Include `js` to boot TBox. For example, to run the shell with WebAssembly utilities, build with both `js` and `wasm`.

```sh
mvn -Pjs,wasm clean package
java -jar dist/target/truffleshell/truffleshell.jar
```

Profiles copy runtime JARs under `dist/target/truffleshell/lib/`. Packaging refreshes those JARs and the coreutils bundle for the selected profiles. Keep `truffleshell.jar`, `lib/`, and any `share/` directory together when moving the distribution.

If the runtime required by the boot entry is missing, JVK cannot start PID 1 and the launcher reports `panic: RUNTIME_NOT_FOUND`. For example, `-Pwasm` alone omits GraalJS, which runs `tbox:init`. A Java `--boot` entry requires Espresso. Once the shell starts, use `runtime list` to check available runtimes.

## Run Java applications

Build with default `-Pall` or `-Pjs,java` and start the distribution from the repository root.

```sh
mvn -Pjs,java clean package
java -jar dist/target/truffleshell/truffleshell.jar
```

At the `tsh>` prompt, use `java -version` to check the Guest JVM. The managed launcher rejects `java --version`.

```text
tsh> java -version
tsh> java -jar application.jar
tsh> java application.jar
tsh> java -cp ./classes com.example.Main
```

`java` is a shell launcher keyword. JVK runs the requested main method in an Espresso JVP. Existing applications can run from compiled classes or a JAR without source changes or a JVK dependency. Compatibility depends on the guest JDK and the Java APIs Espresso supports. Relative paths use the current `tsh` working directory. Espresso uses the host JVM's `java.home` by default and accepts a compatible, complete JDK for one invocation.

```text
tsh> java --java.JavaHome=/path/to/jdk -version
```

The guest JDK's `java.util.spi.ToolProvider` supplies `javac`, `javap`, `jar`, and `javadoc`. The following commands compile and run `Hello.java` from the working directory.

```text
tsh> javac Hello.java
tsh> java -cp . Hello
tsh> javap -classpath . Hello
tsh> jar --create --file hello.jar --main-class Hello Hello.class
tsh> java -jar hello.jar
```

Tool availability and options depend on the guest JDK. Standalone launcher options such as `-J...` are outside this interface. Annotation processors, compiler plugins, and doclets run with the same guest permissions. Espresso runs with EspressoLibs in no-native mode. Java applications that require unsupported native APIs or host process creation need an alternative execution environment.

## Run JavaScript

```text
tsh> js -e 'print("hello")' > hello.txt
tsh> js script.js first second
```

Each script runs in a foreground GraalJS JVP. The shell resolves the script path and passes the remaining arguments through `arguments`. Ctrl-C cancels the foreground script. The script Context has no host class lookup, native access, process creation, or direct filesystem access.

## Run Python

Use `-Pjs,python` or default `-Pall`.

```text
tsh> python --version
tsh> python -c 'print("hello")'
tsh> python script.py first second
tsh> python
```

Python runs in a foreground JVP. Ctrl-C interrupts the current REPL input or evaluation and leaves the REPL open. In a script, an uncaught `KeyboardInterrupt` exits with status 130. `--version`, `-c`, and scripts support output redirection.

To use an existing pure-Python 3.13 virtual environment prepared outside the shell, set `VIRTUAL_ENV` before launching Python.

```text
tsh> export VIRTUAL_ENV=/path/to/venv
tsh> python script.py
tsh> unset VIRTUAL_ENV
```

TruffleShell validates `pyvenv.cfg` and `lib/python3.13/site-packages`. The environment must disable `include-system-site-packages`.

Python scripts and the REPL can also spawn child Python JVPs through standard `subprocess` (`[sys.executable, "--version" | "-c" | "<script.py>", ...]`). JVK intercepts process creation through a caller-bound Truffle `ProcessHandler`, never launches host OS processes, connects piped streams with bounded 64 KiB `BytePipe` channels (supporting `PIPE`, `INHERIT`, merged `stderr=STDOUT`, timeouts, `kill()`, and Ctrl-C), and stops owned children on parent exit or shutdown. Host executables (such as `/bin/true` or `/usr/bin/python3`), native extensions, `pip`, and virtual environment creation are outside the current Python command scope. For `subprocess` calls, use `stdout=PIPE` to capture output; the GraalPy Java POSIX backend currently treats an open file or `DEVNULL` passed as `stdout` as inherited output ([GraalPy issue #1445](https://github.com/oracle/graalpython/issues/1445)).

## Run WebAssembly and coreutils

The default build and `-Pjs,wasm` include GraalWasm and a precompiled Rust implementation of the core utilities. A single multicall module, `share/wasm/coreutils.wasm`, selects the utility by its first argument. The distribution includes its MIT license. [uutils coreutils 0.13.0](https://github.com/uutils/coreutils/releases/tag/0.13.0)

From the directory containing `truffleshell.jar`, these commands run the same utility.

```text
tsh> wasm share/wasm/coreutils.wasm ls -l
tsh> ls -l
```

For the short form, `tsh` locates the module relative to the JAR. GraalWasm exposes the shell's current working directory to the utility as `.` through WASI. After `cd`, `ls` still finds the same module and lists the new directory.

```text
tsh> wc -c share/wasm/coreutils.wasm
tsh> wasm --version
tsh> wasm module.wasm first second
```

Maven downloads and checks the upstream archive's SHA-256 during packaging and caches it in the local Maven repository. Pass `-Dcoreutils.archive=/absolute/path/to/coreutils-0.13.0-wasm32-wasip1.tar.gz` to use an existing archive.

### Build the Deno shell parser

The repository contains the [Rust parser bridge](parser-wasm/), its Cargo manifest and lockfile, and [third-party MIT notices](parser-wasm/THIRD-PARTY-LICENSES.txt). The `parser-wasm` profile resolves the locked dependencies, compiles `deno_task_shell.wasm` under `runtime/target/`, and embeds both the WASM binary and its third-party notices under `META-INF/truffleshell/wasm/` in the executable JAR. Install Cargo and the Rust `wasm32-unknown-unknown` target before using this profile.

```sh
rustup target add wasm32-unknown-unknown
mvn -Pjs,wasm,parser-wasm clean package
java -jar dist/target/truffleshell/truffleshell.jar
```

Use `-Pall,parser-wasm` to include all optional runtimes alongside the Deno parser. Maven's `-o` flag also puts Cargo in offline mode and requires the Rust dependencies to be cached. On a fresh clone, a build without `parser-wasm` uses the JavaScript fallback. The shell also selects `js-fallback` when GraalWasm is absent.

Run `runtime list` inside `tsh` to check the selected parser. With `deno_task_shell-wasm` version 0.33.3, a simple command accepts one redirection. Use `$VAR` or `"$VAR"` for variable expansion. The parser treats `${VAR}` as literal text.

## Shell commands

| Command | Purpose |
| --- | --- |
| `pwd`, `cd <directory>` | Show or change the working directory |
| `export NAME=value`, `unset NAME` | Set or remove an environment variable |
| `alias`, `unalias` | Manage command aliases |
| `ps` | List currently active managed processes |
| `top` | Refresh the process view every second. Press `q` and Enter or Ctrl-C to leave |
| `top -b -n 1` | Print one process snapshot |
| `kill <PID>` | Stop a managed process |
| `jobs`, `wait [PID]` | List or wait for tracked background jobs |
| `runtime list` | List languages, guest JDK selections, and coreutils availability |
| `tsh`, `exit` | Open a nested shell or leave the current shell |
| `shutdown` | From a terminal root, stop TruffleShell and its managed processes |

Java commands support background execution with `&`. Background processes inherit stdout and stderr. The active shell retains terminal input.

```text
tsh> java -jar application.jar > output.txt &
tsh> jobs
tsh> wait
```

Managed commands support multi-stage cross-runtime pipelines with `|` (for example `js -e 'print("a"); print("b")' | python -c 'import sys; print(sys.stdin.read().upper(), end="")' | wc -l`), and output redirection on the final stage with `>` and `>>` for stdout and `2>` and `2>>` for stderr. Leave a space before redirection operators. For a process snapshot in a file or pipeline, use `ps > processes.txt` or `ps | wc -l`. Host engine diagnostics use the host's log stream. The shell supports `&&`, `||`, and command lists. Combined stderr piping (`|&`), background pipelines, stdin redirection, descriptor duplication such as `2>&1`, `fg`, and `bg` are outside the current command set.

In a nested shell, `exit` returns to the parent. The host console's root shell asks for confirmation.

```text
Shut down TruffleShell and stop all running programs? [Y/n]
```

Enter `Y` or press Enter to shut down, or `N` to keep the shell running.

## Docker

Build from the repository root. The default image uses `-Pall` (GraalJS, GraalWasm with coreutils, Espresso, and GraalPy). Set `MAVEN_PROFILES` to select a smaller subset such as `js`, `js,wasm`, or `js,java`. [Dockerfile](Dockerfile)

```sh
docker build -t truffleshell .
docker build --build-arg MAVEN_PROFILES=js,wasm -t truffleshell:js-wasm .
docker run --rm -it --init truffleshell
```

To access files in the current host directory, mount it at `/workspace`.

```sh
docker run --rm -it --init \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  truffleshell
```

The container starts `tsh` in `/workspace` as the `truffleshell` user with UID 1000. Mounted files need permissions appropriate for that user. The image is configured for CLI use.

## Optional host startup cache

On a host JDK with Leyden support, train the host JVM with representative commands and shut down normally to write its AOT cache. The following commands use the default JAR.

```sh
java --add-modules=jdk.internal.vm.ci -Xmx3g \
  -XX:AOTCacheOutput=dist/target/truffleshell.aot \
  -jar dist/target/truffleshell/truffleshell.jar

java --add-modules=jdk.internal.vm.ci -Xmx3g \
  -XX:AOTMode=on -XX:AOTCache=dist/target/truffleshell.aot -Xlog:aot \
  -jar dist/target/truffleshell/truffleshell.jar
```

Use the same host JDK build, executable JAR, runtime dependencies, and JVM settings for both runs. Use a separate cache for each profile configuration. Train again after changing the JDK or rebuilding the JAR. Java JVPs still initialize their own Espresso Contexts.

## Source layout

| Module | Contents |
| --- | --- |
| [jvk-api](jvk-api/) | Public Java API and virtual terminal interfaces |
| [core](core/) | Process lifecycle, runtime policy, and VTS |
| [guest-bootstrap](guest-bootstrap/) | Java guest API provider, I/O, and AWT adapters |
| [runtime](runtime/) | Host launcher, runtime adapters, and [TBox](runtime/src/main/resources/META-INF/truffleshell/tbox/) |
| [parser-wasm](parser-wasm/) | Optional Rust-to-WASM Deno shell parser bridge |
| [dist](dist/) | Executable JAR assembly and optional runtime profiles |

Apps that use JVK features can depend on `jvk-api` with Maven `provided` scope. TruffleShell supplies the API and its guest provider at runtime. `JvkSystem.runApplet` is deprecated. Use `spawn` followed by `waitOutcome` for new managed launches.

JVPs share the host JVM's heap and garbage collector. Per-JVP CPU and memory accounting is unavailable. Applications have the filesystem permissions of the OS user running TruffleShell, within the I/O policy of the selected runtime. The verified setup covers the CLI. Java desktop adapters are subject to their own guest JDK and Espresso version checks.
