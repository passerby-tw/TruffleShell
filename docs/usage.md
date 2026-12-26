# TruffleShell Usage Reference

Detailed reference for building, configuring, and running [TruffleShell](../README.md).

## Requirements

The CLI build and runtime were verified on Linux x86-64 with GraalVM Community 25.5.5.0.3 (JDK 25.0.5.0.3) and Maven 3.8.7. The Maven reactor pins the language SDKs and compiles project classes for Java 17. Use a complete JDK from the verified environment to build and run the distribution. [Maven configuration](../pom.xml)

```sh
java -version
mvn -version
```

## How the shell starts

The default distribution includes all four runtimes and initializes each on demand. JVK starts PID 1 at `tbox:init`. GraalJS runs [init.js](../runtime/src/main/resources/META-INF/truffleshell/tbox/init.js), which asks JVK to create a terminal and start [tsh.js](../runtime/src/main/resources/META-INF/truffleshell/tbox/tsh.js) in a separate JVP. Both programs belong to TBox.

The `java` command that launches TruffleShell starts the host JVM. You can run JavaScript, WebAssembly, and Python commands before starting a guest Java VM. Espresso initializes when you first launch a Java application or JDK tool at `tsh>`.

## Choose a smaller distribution

| Maven profile | Included in `dist/target/truffleshell/` |
| --- | --- |
| `-Pall` (default) | GraalJS, GraalWasm with coreutils, Espresso, and GraalPy |
| `-Pjs` | GraalJS (required to boot the default `tbox:init` / `tsh>` shell) |
| `-Pjava` | Espresso for Java applications and JDK tools |
| `-Ppython` | GraalPy for Python scripts and the REPL |
| `-Pwasm` | GraalWasm and the uutils WASI coreutils bundle |
| `-Pweb-xterm` | JLine (`jline-terminal`, `jline-reader`), xterm.js, and Ace editor assets for `--web` |
| `-Pparser-wasm` | Optional Rust-built `deno_task_shell.wasm` parser bridge |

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

## Run JavaScript shell scripts and `-c`

Run `.js` or `.mjs` scripts directly from the host CLI, inside `tsh>`, or run a single shell command string with `-c`.

```sh
java -jar dist/target/truffleshell/truffleshell.jar fruit.mjs arg1 arg2
java -jar dist/target/truffleshell/truffleshell.jar -- -leading-dash.mjs arg1
java -jar dist/target/truffleshell/truffleshell.jar -c 'echo pear | cat'
```

```text
tsh> tsh fruit.mjs arg1 arg2
tsh> tsh -- -leading-dash.mjs arg1
tsh> tsh -c 'echo pear | cat'
```

Host one-shot mode runs the script or command in a restricted `tsh` script JVP, cleans up all child pipelines on exit, shuts down cleanly without prompting, and returns the exit status. Relative imports are read-only and confined to the real parent directory of the entry script.

Scripts import the API explicitly—there is no global `$`:

```js
import { $, CommandBuilder, ShellError } from "tsh";
```

- **Tagged template interpolation**: scalar values (`string`, `number`, `boolean`) are inserted as literal word fragments after parsing; `string[]` is allowed only as a standalone unquoted argument; `null` and `undefined` throw `TypeError`; shell syntax requires explicit `$.raw(str)`.
- **Lazy builders**: each `await builder` or terminal call (`.text()`, `.lines()`, `.json()`, `.bytes()`) starts a new execution; awaiting the same returned `Promise` shares that single result.
- **Streams and limits**: `.stdinText()` and `.stdinBytes()` feed input via a dedicated thread and 64 KiB `BytePipe` (single pipeline only). Captured stdout and stderr share a default 16 MiB budget across the command list.
- **Helpers**: `$.args`, `$.scriptPath`, `$.cwd()`, `$.cd(dir)`, `$.env`, `$.setEnv(k, v)`, `$.raw(text)`.
- **Controlled shebang**: explicit paths (`./`, `../`, `/`) in `tsh>` or tagged templates inspect the first line (up to 4096 bytes) for `#!/usr/bin/env <name>` or an absolute interpreter path ending in `<name>` with no extra arguments. Approved names are `tsh`, `js`, `python`, and `python3`. The shell never searches host `PATH` and rejects forms such as `#!/usr/bin/env -S tsh` or `#!/bin/bash`.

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

The repository contains the [Rust parser bridge](../parser-wasm/), its Cargo manifest and lockfile, and [third-party MIT notices](../parser-wasm/THIRD-PARTY-LICENSES.txt). The `parser-wasm` profile resolves the locked dependencies, compiles `deno_task_shell.wasm` under `runtime/target/`, and embeds both the WASM binary and its third-party notices under `META-INF/truffleshell/wasm/` in the executable JAR. Install Cargo and the Rust `wasm32-unknown-unknown` target before using this profile.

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

Managed commands support multi-stage cross-runtime pipelines with `|` and output redirection on the final stage with `>` and `>>` for stdout and `2>` and `2>>` for stderr. Leave a space before redirection operators. For a process snapshot in a file or pipeline, use `ps > processes.txt` or `ps | wc -l`. Host engine diagnostics use the host's log stream. The shell supports `&&`, `||`, `;`, and command lists. Combined stderr piping (`|&`), background pipelines, stdin redirection, descriptor duplication such as `2>&1`, `fg`, and `bg` are outside the current command set.

In a nested shell, `exit` returns to the parent. The host console's root shell asks for confirmation.

```text
Shut down TruffleShell and stop all running programs? [Y/n]
```

Enter `Y` or press Enter to shut down, or `N` to keep the shell running.

### Aliases

Define shortcuts for single managed invocations with `alias NAME='command ...'`, list them with `alias`, and remove them with `unalias NAME`. Aliases must expand to a single simple command (no pipelines or redirections).

```text
tsh> alias ll='ls -l'
tsh> alias
alias ll='ls -l'
tsh> unalias ll
```

## Example Java applications

Existing Java applications can run inside `tsh>` without source changes or a JVK dependency. The examples below were exercised on Linux x86-64 with GraalVM Community 25.5.5.0.3 (Guest JDK 25.0.5.0.3) in EspressoLibs no-native mode.

### Maven

TruffleShell does not fall back to host `PATH`, and the system `mvn` script is a native shell wrapper. Because managed `java` does not accept arbitrary `-Dkey=value` options, you can launch Maven's `plexus-classworlds` runner through a small Java helper class (`Mvn.java`):

```java
public class Mvn {
  public static void main(String[] args) throws Exception {
    System.setProperty("classworlds.conf", "/usr/share/maven/bin/m2.conf");
    System.setProperty("maven.home", "/usr/share/maven");
    System.setProperty("maven.multiModuleProjectDirectory", System.getProperty("user.dir"));
    System.setProperty("jansi.force", "false");
    org.codehaus.plexus.classworlds.launcher.Launcher.main(args);
  }
}
```

Compile `Mvn.java` with the same JDK major version as the TruffleShell host JVM, then register an alias inside `tsh`:

```sh
javac -cp /usr/share/maven/boot/plexus-classworlds-2.x.jar Mvn.java
```

```text
tsh> alias mvn='java -cp /path/to/mvn-helper:/usr/share/maven/boot/plexus-classworlds-2.x.jar Mvn'
tsh> mvn -version
tsh> mvn -o -B package
```

Notes:

- Pass `-Xss8m` to the host `java` command when running deep Maven reactors inside Espresso.
- On Linux x86-64 with GraalVM 25.5.5.0.3 (Guest JDK 25.0.5.0.3), managed `ProcessBuilder` supports the selected guest JDK's `bin/java` and `bin/javac` launchers (for example, `exec-maven-plugin` invocations).
- File `setLastModified`, `setReadOnly`, `renameTo`, `Files.getPosixFilePermissions` / `setPosixFilePermissions`, `PosixFileAttributeView` / `PosixFileAttributes` (via `TruffleFile`), `FileChannel.force`, and `RandomAccessFile` read/write/position operations are supported on the pinned Linux x86-64 runtime. Older plugins such as `maven-jar-plugin:2.4` should still be verified or upgraded to `3.4.2` or newer.

### Eclipse JGit

[Eclipse JGit](https://www.eclipse.org/jgit/) provides a pure-Java Git CLI (`org.eclipse.jgit.pgm`) that runs inside `tsh>` without invoking host `/usr/bin/git`.

Download the standalone `org.eclipse.jgit.pgm` executable archive (tested with `7.8.1.202611041320-r`) and save it with a `.jar` extension so the managed `java -jar` launcher accepts it. Do **not** strip the shell preamble from the downloaded `.sh` archive—its ZIP central directory offsets are relative to byte 0.

```text
tsh> alias jgit='java -jar /path/to/jgit.jar'
tsh> jgit version
tsh> jgit clone file:///path/to/repo /path/to/dest
tsh> jgit clone https://github.com/passerby-tw/awterm.git
```

Notes:

- Verified with `version`, local `file://` `clone`, and HTTPS `clone` from GitHub (object transfer, delta resolution, `pack` `force`, read-only packfile protection, ref update, and working-tree checkout).
- JGit logs an expected warning when it attempts to run `/usr/bin/git` (`Only the selected Guest Java launcher is supported`); this does not block pure-Java operations.
- Requires the pinned Linux x86-64 runtime for the EspressoLibs file, channel, and POSIX attribute substitutions listed above.

### AWTerm (desktop terminal)

[AWTerm](https://github.com/passerby-tw/awterm) is an optional Swing/JediTerm desktop frontend that attaches to TruffleShell's Virtual Terminal Service (VTS) over the same guest JVM without a host PTY or native shell.

Build `awterm.jar` (either on the host or inside `tsh` using the Maven helper above):

```sh
git clone https://github.com/passerby-tw/awterm.git
cd awterm
mvn clean package
```

Launch it from an interactive `tsh>` prompt in a desktop session with a graphical display (`DISPLAY` set):

```text
tsh> java -jar /path/to/awterm/target/awterm.jar
```

Notes:

- Linux x86-64 only, with pinned `(Espresso engine, Guest JDK)` pairs: `(25.4.4.1.1, 25.0.4.1.1)` and `(25.5.5.0.3, 25.0.5.0.3)`. Running without a display throws `HeadlessException`.
- Ctrl-C forwards `0x03` to AWTerm's own VTS endpoint interrupt; closing the last frontend prompts `(S)hutdown / (C)ontinue` before stopping TruffleShell.

## Web console and Ace editor

Build with `-Pall,web-xterm` (or `-Pjs,web-xterm` without Java, Python, or WebAssembly) and pass `--web` or `--web=<port>` in interactive mode:

```sh
mvn -Pall,web-xterm clean package
java -jar dist/target/truffleshell/truffleshell.jar --web
java -jar dist/target/truffleshell/truffleshell.jar --web=8080
```

Online builds download and SHA-256-verify the pinned assets under `~/.m2/repository/truffleshell/web/` (`@xterm/xterm` 5.5.0, `@xterm/addon-fit` 0.10.0, JLine 3.30.17 license, and `ace-builds` 1.45.2 `src-min-noconflict/` files with `ACE-LICENSE`). Offline builds (`-o`) require those files to be pre-cached there. See [dist/pom.xml](../dist/pom.xml) for the exact URLs and checksums.

- **Security and lifecycle**: Binds strictly to `127.0.0.1` and prints a one-time URL (`#token=...`, 5-minute TTL) to stderr after PID 1 is ready. All endpoints enforce exact `Host`, `Origin` (required on `POST`/`PUT`/`DELETE`), bearer authentication, `no-store`, `nosniff`, `no-referrer`, and CSP (`script-src 'self'`). `--web` cannot be combined with `--boot`, `-c`, or a script file.
- **Multi-VT terminals**: Open up to eight Web terminals (`Alt+1`–`Alt+8`). Output shares one multiplexed SSE stream with a 256 KiB / 4,096-event ring buffer per VT, a 10-second slow-reader watchdog, and a 30-second disconnect grace window. Losing the session after disconnect timeout requires restarting TruffleShell.
- **Line editing**: Each Web VT uses a pure-Java JLine `LineDisciplineTerminal` (`xterm-256color`) and `LineReader` on the host JVM (no `jline-native`, no `stty`, no Espresso). At the `tsh>` prompt, arrow keys, history, Tab completion, and Ctrl-C are handled by JLine; when a foreground program owns the terminal, it receives input directly.
- **Ace editor tabs**: Open files with `tsh> edit <file>` (only inside a Web VT; relative paths use that shell's `cwd`) or the toolbar **Edit** button (relative paths use the startup directory). `edit` sends a structured `open_editor` event over SSE and returns immediately without allocating a PID or VT slot (program `stdout` cannot spoof `open_editor`). Up to eight editor tabs can stay open alongside terminals, and Ace loads on demand with `useWorker: false`.
- **File API (`GET`/`PUT /api/file`)**: Uses the OS user's permissions (the startup directory is only the default base for relative paths, not a chroot). Rejects trailing symlinks (including broken links), directories, files over 1 MiB (`413`), NUL bytes or invalid UTF-8 (`415`), and non-`application/json` `PUT` bodies (`415`). Preserves UTF-8 BOM, line endings (`LF`/`CRLF`/`NONE`; `MIXED` opens read-only), and POSIX permissions. Updates verify `expectedSha256` (`409` on conflict) and request atomic replacement; creates use `CREATE_NEW` (`201`).
- **Closing tabs**: `exit` or Ctrl-D on an empty line exits a nested shell or closes the current Web VT. Closing an editor tab does not affect any VT (dirty tabs prompt for confirmation). `shutdown` stops the whole JVM; confirming shutdown in the host console also closes all Web terminals and releases the port.

On non-Web consoles, `edit` reports `COMMAND_NOT_AVAILABLE: edit requires --web console`.

## Docker

Build from the repository root. The default image uses `-Pall` (GraalJS, GraalWasm with coreutils, Espresso, and GraalPy). Set `MAVEN_PROFILES` to select a smaller subset such as `js`, `js,wasm`, or `js,java`. [Dockerfile](../Dockerfile)

```sh
docker build -t truffleshell .
docker build --build-arg MAVEN_PROFILES=js,wasm -t truffleshell:js-wasm .
docker run --rm -it --init truffleshell
```

To use `--web` in Docker on Linux (the server binds strictly to `127.0.0.1`), pass `MAVEN_PROFILES=all,web-xterm` and `--network=host`:

```sh
docker build --build-arg MAVEN_PROFILES=all,web-xterm -t truffleshell:web .
docker run --rm -it --init --network=host \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  truffleshell:web --web=8080
```

To access files in the current host directory, mount it at `/workspace`.

```sh
docker run --rm -it --init \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  truffleshell
```

The container starts `tsh` in `/workspace` as the `truffleshell` user with UID 1000. Mounted files need permissions appropriate for that user. The image is configured for CLI use.

## Integrate with VS Code

TruffleShell works directly as an integrated terminal profile in VS Code (and compatible editors such as VSCodium), letting the editor handle file navigation, Git, search, and IME while TruffleShell runs managed JS, Python, Java, and WebAssembly commands in one JVM.

Add a terminal profile in `settings.json` (replace `/path/to/truffleshell.jar` with the distribution path, keeping `lib/` and `share/` alongside it):

```json
{
  "terminal.integrated.profiles.linux": {
    "TruffleShell": {
      "path": "java",
      "args": ["-jar", "/path/to/truffleshell.jar"]
    }
  }
}
```

Or launch TruffleShell inside Docker with the current workspace bind-mounted at `/workspace` (the container runs as UID 1000):

```json
{
  "terminal.integrated.profiles.linux": {
    "TruffleShell (Docker)": {
      "path": "docker",
      "args": [
        "run", "--rm", "-it", "--init",
        "--mount", "type=bind,source=${workspaceFolder},target=/workspace",
        "truffleshell"
      ]
    }
  }
}
```

On Linux, add `"--network=host"` before the image name and `"--web=8080"` after it to expose the Web console from the same container.

Use `--web` instead when you want a zero-install browser console with multi-VT terminals and Ace editor tabs.

Type definitions (`tsh.d.ts`) and Debug Adapter Protocol integration (`--dap` / `dap-tool`) are not currently bundled in the distribution.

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

## API and runtime notes

Apps that use JVK features can depend on `jvk-api` with Maven `provided` scope. TruffleShell supplies the API and its guest provider at runtime. `JvkSystem.runApplet` is deprecated. Use `spawn` followed by `waitOutcome` for new managed launches.

JVPs share the host JVM's heap and garbage collector. Per-JVP CPU and memory accounting is unavailable. Applications have the filesystem permissions of the OS user running TruffleShell, within the I/O policy of the selected runtime. The verified setup covers the CLI. Java desktop adapters are subject to their own guest JDK and Espresso version checks.
