# TruffleShell

TruffleShell grew out of [Espressh](https://github.com/passerby-tw/espressh), a shell for Espresso.

<img width="240" height="240" alt="truffleshell-icon-round" src="https://github.com/user-attachments/assets/464c6f93-94f2-4675-9023-38e2f147b984" />

TruffleShell is a shell for Truffle. Run JavaScript, Java, Python, and WebAssembly programs as managed processes in one JVM from the same `tsh>` prompt—or write shell scripts in JavaScript with `import { $ } from "tsh"`.

Each Java Virtual Process (JVP) has its own language Context and logical PID. The Java Virtual Kernel (JVK) manages startup, bounded I/O pipes, cancellation, and shutdown. The Virtual Terminal Service (VTS) routes terminal input to the foreground process.

See the [full usage reference](docs/usage.md) for Java JDK tools, Python virtual environments and `subprocess`, offline coreutils/`parser-wasm` builds, Docker options, and host AOT caching.

## Articles

- [TruffleShell in the Browser: A Terminal and a Text Editor](https://bgplayground.blogspot.com/2026/12/truffleshell-in-browser-terminal-and.html) — multi-VT xterm.js, JLine line editing, and Ace editor tabs with `edit`
- [Writing Shell Scripts in JavaScript with TruffleShell](https://bgplayground.blogspot.com/2026/12/writing-shell-scripts-in-javascript.html) — `import { $ } from "tsh"`, tagged templates, `-c`, and managed shebang
- [Using Deno’s Shell Parser in TruffleShell](https://bgplayground.blogspot.com/2026/12/using-denos-shell-parser-in-truffleshell.html) — `deno_task_shell.wasm`, AST parsing, and cross-JVP pipelines
- [A Shell for Truffle, Running Polyglot Apps in One JVM](https://bgplayground.blogspot.com/2026/12/a-shell-for-truffle-running-polyglot.html) — moving from JBox to TBox and running four runtimes on demand
- [Run multiple Java applications in a single JVM](https://bgplayground.blogspot.com/2026/11/run-multiple-java-applications-in.html) — Espresso, JVK, and virtual terminals

## Requirements

Verified on Linux x86-64 with **GraalVM Community 25.5.5.0.3 (JDK 25.0.5.0.3)** and **Maven 3.8.7** ([pom.xml](pom.xml)). The optional `parser-wasm` profile also requires Cargo and the Rust `wasm32-unknown-unknown` target.

## Build and run

```sh
mvn clean package
java -jar dist/target/truffleshell/truffleshell.jar
```

The default `-Pall` build bundles GraalJS, GraalWasm with [uutils coreutils 0.13.0](https://github.com/uutils/coreutils/releases/tag/0.13.0), Espresso, and GraalPy under `dist/target/truffleshell/` (`lib/` and `share/`). Keep `truffleshell.jar`, `lib/`, and `share/` together when moving the distribution.

### Cross-runtime pipelines

Connect JavaScript, WebAssembly, and Python in one pipeline without temporary files ([how the parser works](https://bgplayground.blogspot.com/2026/12/using-denos-shell-parser-in-truffleshell.html)):

```text
tsh> js -e 'print("pear"); print("apple"); print("pear")' | sort | python -c 'import sys; print(sys.stdin.read(), end="")'
apple
pear
pear
```

Output redirection on the final stage supports `>`, `>>`, `2>`, and `2>>` (leave a space before the operator). The shell also supports `&&`, `||`, `;`, and background Java execution with `&`.

### JavaScript shell scripts and `-c`

Save this as `fruit.mjs` ([walkthrough](https://bgplayground.blogspot.com/2026/12/writing-shell-scripts-in-javascript.html)):

```js
import { $ } from "tsh";

const fruit = ["pear", "apple", "pear"];
const names = await $`sort | uniq`
  .stdinText(fruit.join("\n") + "\n")
  .lines();

print(JSON.stringify({ count: fruit.length, names }));
```

Run it directly from the host, inside `tsh>`, or pass a one-shot command with `-c`:

```sh
java -jar dist/target/truffleshell/truffleshell.jar fruit.mjs
java -jar dist/target/truffleshell/truffleshell.jar -c 'echo pear | cat'
```

```text
tsh> tsh fruit.mjs
tsh> tsh -c 'echo pear | cat'
```

Explicit paths (`./`, `../`, `/`) also support controlled shebang dispatch for `tsh`, `js`, `python`, and `python3` (for example `#!/usr/bin/env tsh` or `#!/usr/bin/env python3`). Plain `js script.js` stays isolated without `tsh` or filesystem access.

### Integrate with VS Code (optional)

Add TruffleShell as an integrated terminal profile in VS Code (or VSCodium) `settings.json`, keeping `lib/` and `share/` alongside `truffleshell.jar`:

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

See the [full usage reference](docs/usage.md#integrate-with-vs-code) for the Docker terminal profile. Type definitions (`tsh.d.ts`) and Debug Adapter Protocol (`--dap` / `dap-tool`) are not currently bundled.

### Web console (optional)

The optional `web-xterm` profile packages JLine (`jline-terminal` and `jline-reader`, 3.30.17), `@xterm/xterm` 5.5.0 with `@xterm/addon-fit` 0.10.0, and `ace-builds` 1.45.2 (`src-min-noconflict/`, worker disabled). Online builds download the pinned assets and license files into `~/.m2/repository/truffleshell/web/` and verify their SHA-256 checksums. Offline builds (`-o`) require them to be pre-cached there. See [dist/pom.xml](dist/pom.xml) for the pinned URLs and checksums.

```sh
mvn -Pall,web-xterm clean package
java -jar dist/target/truffleshell/truffleshell.jar --web
```

Open the one-time URL printed to stderr (valid for five minutes). The server listens strictly on `127.0.0.1` (use `--web=8080` to select a port). Web mode requires an interactive session and cannot be combined with `--boot`, `-c`, or a script file.

- Open up to eight Web terminals (`Alt+1`–`Alt+8`). A disconnected browser has a 30-second reconnect window.
- At the `tsh>` prompt, JLine handles arrow keys, history, Tab completion, and Ctrl-C. When a program owns the terminal, it receives input directly.
- Open files as browser tabs with `tsh> edit <file>` (relative to that shell's `cwd`) or the toolbar **Edit** button (relative to the startup directory). Editor tabs use Ace with `Ctrl-S`/`Cmd-S` save, up to eight tabs, no PID, and no Espresso startup. Files use the OS user's permissions, up to 1 MiB UTF-8 text, with SHA-256 conflict detection (`409`).
- `exit` or Ctrl-D on an empty line returns from a nested shell or closes the current Web terminal. `shutdown` stops the whole JVM. See the [full usage reference](docs/usage.md#web-console-and-ace-editor) for details.

## Maven profiles

| Profile | Included |
| --- | --- |
| `-Pall` (default) | GraalJS, GraalWasm with coreutils, Espresso, and GraalPy |
| `-Pjs` | GraalJS (required to boot the default `tbox:init` / `tsh>` shell) |
| `-Pjava` | Espresso for Java apps and JDK tools (`javac`, `javap`, `jar`, `javadoc`) |
| `-Ppython` | GraalPy (`--version`, `-c`, `.py`, REPL, pure-Python `VIRTUAL_ENV`, managed `subprocess`) |
| `-Pwasm` | GraalWasm and `share/wasm/coreutils.wasm` |
| `-Pweb-xterm` | JLine, local xterm.js, and Ace editor assets for the [Web console](#web-console-optional). Combine with `all` or `js`. |
| `-Pparser-wasm` | Optional Rust-built `deno_task_shell.wasm` parser bridge ([parser-wasm/](parser-wasm/)) |

Selecting individual runtime profiles deactivates `all`; include `js` to boot TBox (for example `mvn -Pjs,wasm,parser-wasm clean package`). Check the active runtimes and parser with `runtime list`. Without `parser-wasm` (or GraalWasm), `tsh` uses `js-fallback`.

## Common commands

| Command | Purpose |
| --- | --- |
| `js -e <code>` / `js <file.js>` | Run isolated GraalJS |
| `tsh <file.mjs>` / `tsh -c <cmd>` | Run a controlled JS shell script or single command |
| `java -jar <app.jar>` / `javac` / `jar` | Run Java apps or guest JDK tools in Espresso (supports `--java.JavaHome=...`) |
| `python [-c <code> \| <file.py>]` | Run GraalPy or REPL (managed `subprocess` uses `stdout=PIPE`, [GraalPy #1445](https://github.com/oracle/graalpython/issues/1445)) |
| `wasm <mod.wasm>` / `ls`, `cat`, `sort`, ... | Run WebAssembly modules and bundled WASI coreutils |
| `ps`, `top`, `kill <PID>`, `jobs`, `wait` | Inspect and manage JVPs and background Java jobs |
| `pwd`, `cd`, `export`, `unset`, `alias`, `unalias` | Shell state and aliases |
| `runtime list`, `tsh`, `exit`, `shutdown` | Inspect runtimes, open nested shell, exit, or shut down |
| `edit <file>` | Open a file in an Ace editor tab (Web console only) |

## Docker

Build with `-Pall` by default or override `MAVEN_PROFILES` ([Dockerfile](Dockerfile)):

```sh
docker build -t truffleshell .
docker run --rm -it --init \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  truffleshell
```

To use `--web` in Docker on Linux (the server binds strictly to `127.0.0.1`), pass `MAVEN_PROFILES=all,web-xterm` and `--network=host`:

```sh
docker build --build-arg MAVEN_PROFILES=all,web-xterm -t truffleshell:web .
docker run --rm -it --init --network=host \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  truffleshell:web --web=8080
```

## Source layout

| Module | Contents |
| --- | --- |
| [jvk-api](jvk-api/) | Public Java API and virtual terminal interfaces |
| [core](core/) | Process lifecycle, runtime policy, and VTS |
| [guest-bootstrap](guest-bootstrap/) | Java guest API provider, I/O, and AWT adapters |
| [runtime](runtime/) | Host launcher, runtime adapters, and [TBox](runtime/src/main/resources/META-INF/truffleshell/tbox/) |
| [parser-wasm](parser-wasm/) | Optional Rust-to-WASM Deno shell parser bridge and [MIT notices](parser-wasm/THIRD-PARTY-LICENSES.txt) |
| [dist](dist/) | Executable JAR assembly and optional runtime profiles |

## Notes and limits

- JVPs share the host JVM heap and GC; per-JVP CPU/memory accounting is unavailable.
- Never falls back to host `PATH`, host shells, or host OS processes.
- Espresso runs with EspressoLibs in no-native mode.
- Not currently supported: `|&`, background pipelines, `<` stdin redirection, FD duplication (`2>&1`), `fg`/`bg`, TypeScript execution, and host OS executables inside Python `subprocess`.
- Optional Leyden host AOT cache (`-XX:AOTCacheOutput=...` / `-XX:AOTCache=...`) works with `-Xmx3g` and `--add-modules=jdk.internal.vm.ci` on JDKs with Leyden support.
