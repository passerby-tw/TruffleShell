import * as sys from "jvk:shell";
import * as path from "node:path";
import { expandWord, parseLine, parserBackend } from "tsh:parser";

const BUILTINS = new Set([
  "cd",
  "pwd",
  "echo",
  "set",
  "export",
  "unset",
  "alias",
  "unalias",
  "edit",
  "ps",
  "kill",
  "shutdown",
  "jobs",
  "wait",
  "runtime",
  "exit",
]);

const STATEFUL_BUILTINS = new Set([
  "cd",
  "set",
  "export",
  "unset",
  "alias",
  "unalias",
  "edit",
  "kill",
  "shutdown",
  "jobs",
  "wait",
  "runtime",
  "exit",
]);

const COREUTILS_APPLETS = new Set([
  "[",
  "arch",
  "b2sum",
  "base32",
  "base64",
  "basename",
  "basenc",
  "cat",
  "cksum",
  "comm",
  "cp",
  "csplit",
  "cut",
  "date",
  "dd",
  "dir",
  "dircolors",
  "dirname",
  "expand",
  "expr",
  "factor",
  "false",
  "fmt",
  "fold",
  "head",
  "hostid",
  "join",
  "link",
  "ln",
  "ls",
  "md5sum",
  "mkdir",
  "mktemp",
  "mv",
  "nl",
  "nproc",
  "numfmt",
  "od",
  "paste",
  "pathchk",
  "pr",
  "printenv",
  "printf",
  "ptx",
  "readlink",
  "realpath",
  "rm",
  "rmdir",
  "seq",
  "sha1sum",
  "sha224sum",
  "sha256sum",
  "sha384sum",
  "sha512sum",
  "shred",
  "shuf",
  "sleep",
  "sort",
  "split",
  "sum",
  "tac",
  "tail",
  "tee",
  "test",
  "touch",
  "tr",
  "true",
  "truncate",
  "tsort",
  "tty",
  "uname",
  "unexpand",
  "uniq",
  "unlink",
  "vdir",
  "wc",
  "yes",
]);

const TERMINAL_STATES = new Set(["EXITED", "FAILED", "CANCELLED"]);
const JAVA_HOME_OPTION = "--java.JavaHome=";
const IDENTIFIER_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;

let cwd = sys.initialCwd();
const initialEnvObj = sys.initialEnv();
const vars = new Map();
const exported = new Set();
for (const key of Object.keys(initialEnvObj)) {
  vars.set(key, String(initialEnvObj[key]));
  exported.add(key);
}
const aliases = new Map();
const backgroundJobs = new Map(); // pid -> { jobId, pid, command }
let nextJobId = 1;
const bootClasspath = Array.from(sys.bootClasspath());
const shellRuntime = sys.runtimeId();
let lastStatus = 0;

function lookupVar(name) {
  return vars.has(name) ? vars.get(name) : "";
}

function currentEnvSnapshot() {
  const keys = [];
  const values = [];
  for (const key of exported) {
    if (vars.has(key)) {
      keys.push(key);
      values.push(vars.get(key));
    }
  }
  return { keys, values };
}

function configError(message) {
  const err = new Error(`CONFIG_ERROR: ${message}`);
  err.truffleShellError = true;
  return err;
}

function unavailableError(message) {
  const err = new Error(message);
  err.truffleShellError = true;
  return err;
}

function expandAliases(words) {
  if (words.length === 0) return words;
  const first = words[0];
  const expansion = aliases.get(first);
  if (!expansion) return words;
  const expanded = [...expansion, ...words.slice(1)];
  if (expanded.length > 0 && aliases.has(expanded[0])) {
    throw unavailableError("Recursive/chained alias is not supported");
  }
  return expanded;
}

function buildRequest(runtimeId, argv, classpath, cmd) {
  const env = currentEnvSnapshot();
  return {
    runtimeId,
    argv,
    cwd,
    environmentKeys: env.keys,
    environmentValues: env.values,
    classpath,
    stdoutPath: cmd.stdout ? sys.resolvePath(cwd, cmd.stdout.path) : null,
    stdoutAppend: cmd.stdout ? cmd.stdout.append : false,
    stderrPath: cmd.stderr ? sys.resolvePath(cwd, cmd.stderr.path) : null,
    stderrAppend: cmd.stderr ? cmd.stderr.append : false,
  };
}

function displayVariables(onlyExported) {
  const names = Array.from(onlyExported ? exported : vars.keys())
    .filter((k) => vars.has(k))
    .sort();
  let out = "";
  for (const name of names) {
    out += (onlyExported ? "export " : "") + `${name}=${vars.get(name)}\n`;
  }
  return out;
}

function displayPs() {
  const rows = Array.from(sys.processList());
  let out = "PID\tPPID\tVT\tSTATE\tRUNTIME\tCOMMAND\n";
  for (const row of rows) {
    if (TERMINAL_STATES.has(row.state)) continue;
    const vt = Number(row.terminalId) >= 0 ? String(row.terminalId) : "-";
    out += `${row.pid}\t${row.parentPid}\t${vt}\t${row.state}\t${row.runtimeId}\t${row.command}\n`;
  }
  sys.writeOut(out);
}

function displayRuntimes() {
  const info = sys.runtimeList();
  let out = `Host Java: ${info.hostVersion} (${info.hostJavaHome})\n`;
  out += `Espresso: ${info.espressoVersion}\n`;
  if (info.languages) {
    out += `Languages: ${Array.from(info.languages).join(", ")}\n`;
  }
  const cuPath = sys.coreutilsPath();
  out += `Coreutils: ${cuPath ? cuPath : "not installed"}\n`;
  out += `Parser: ${parserBackend}\n`;
  const list = Array.from(info.runtimes);
  for (const rt of list) {
    const active = rt.id === shellRuntime ? "*" : " ";
    out += `${active} ${rt.id}\t${rt.version}\t${rt.vendor}\t${rt.javaHome}\n`;
  }
  sys.writeOut(out);
}

function refreshRuntimes() {
  const info = sys.runtimeList();
  const list = Array.from(info.runtimes);
  sys.writeOut(`Refreshed ${list.length} registered runtime profile(s) (active: ${shellRuntime})\n`);
}

function displayJobs() {
  const liveByPid = new Map();
  for (const row of Array.from(sys.processList())) {
    liveByPid.set(Number(row.pid), row.state);
  }
  let out = "";
  for (const [pid, job] of Array.from(backgroundJobs.entries())) {
    const state = liveByPid.get(pid) || "EXITED";
    out += `[${job.jobId}]\t${pid}\t${state}\t${job.command}\n`;
    if (TERMINAL_STATES.has(state)) {
      backgroundJobs.delete(pid);
    }
  }
  if (out) sys.writeOut(out);
}

function waitJobs(words) {
  if (words.length > 2) throw configError("Usage: wait [pid]");
  if (words.length === 2) {
    if (!/^[0-9]+$/.test(words[1])) throw configError("Usage: wait [positive PID]");
    const pid = Number(words[1]);
    if (!backgroundJobs.has(pid)) throw configError(`No tracked background job for PID ${pid}`);
    const outcome = sys.waitOutcome(pid);
    backgroundJobs.delete(pid);
    return outcomeStatus(outcome);
  }
  let status = 0;
  for (const pid of Array.from(backgroundJobs.keys())) {
    const outcome = sys.waitOutcome(pid);
    backgroundJobs.delete(pid);
    status = outcomeStatus(outcome);
  }
  return status;
}

function outcomeStatus(outcome) {
  if (outcome.state === "EXITED") return Number(outcome.exitCode ?? 0);
  if (outcome.state === "CANCELLED") return 130;
  const err = outcome.error || "START_FAILED";
  const msg = outcome.message || "";
  sys.writeErr(`COMMAND_FAILED: ${err}${msg ? ": " + msg : ""}\n`);
  return 1;
}

function confirmShutdown() {
  while (true) {
    const reply = sys.readLine("Shut down TruffleShell and stop all running programs? [Y/n] ");
    if (reply.eof) return false;
    if (reply.interrupted) {
      sys.writeOut("\n");
      return false;
    }
    const answer = reply.text.trim().toLowerCase();
    if (answer === "" || answer === "y") return true;
    if (answer === "n") return false;
  }
}

function runBuiltin(words, cmd, isAsync) {
  const name = words[0];
  if (isAsync) throw unavailableError("Builtin cannot run in background");
  if (cmd.redirected) throw unavailableError("Builtin output redirection is not supported");

  if (name === "exit") {
    if (words.length !== 1) throw configError("exit does not accept arguments");
    if (!sys.terminalState().root || sys.tryCloseTerminal()) return { exitShell: true, status: 0 };
    if (confirmShutdown()) {
      sys.requestShutdown();
      return { exitShell: true, status: 0 };
    }
    return { exitShell: false, status: 0 };
  }
  if (name === "shutdown") {
    if (words.length !== 1) throw configError("shutdown does not accept arguments");
    if (!sys.terminalState().root) {
      throw unavailableError("shutdown requires the root terminal shell");
    }
    sys.requestShutdown();
    return { exitShell: true, status: 0 };
  }
  if (name === "pwd") {
    sys.writeOut(cwd + "\n");
    return { exitShell: false, status: 0 };
  }
  if (name === "echo") {
    sys.writeOut(words.slice(1).join(" ") + "\n");
    return { exitShell: false, status: 0 };
  }
  if (name === "edit") {
    if (words.length !== 2 || !words[1]) throw configError("edit expects a single file path");
    const target = words[1];
    // Preserve link/.. until WebFileService resolves the parent on the host filesystem.
    const base = cwd.endsWith(path.sep) ? cwd : cwd + path.sep;
    sys.openEditor(path.isAbsolute(target) ? target : base + target);
    return { exitShell: false, status: 0 };
  }
  if (name === "cd") {
    if (words.length > 2) throw configError("cd takes at most one directory");
    const target = words.length === 1 ? (vars.get("HOME") || sys.initialCwd()) : words[1];
    cwd = sys.resolveDirectory(cwd, target);
    return { exitShell: false, status: 0 };
  }
  if (name === "set") {
    if (words.length === 1) {
      sys.writeOut(displayVariables(false));
      return { exitShell: false, status: 0 };
    }
    for (const arg of words.slice(1)) {
      const eq = arg.indexOf("=");
      if (eq <= 0) throw configError("set NAME=VALUE");
      const key = arg.slice(0, eq);
      if (!IDENTIFIER_RE.test(key)) throw configError(`Invalid variable name: ${key}`);
      vars.set(key, arg.slice(eq + 1));
    }
    return { exitShell: false, status: 0 };
  }
  if (name === "export") {
    if (words.length === 1 || (words.length === 2 && words[1] === "-p")) {
      sys.writeOut(displayVariables(true));
      return { exitShell: false, status: 0 };
    }
    for (const arg of words.slice(1)) {
      const eq = arg.indexOf("=");
      if (eq > 0) {
        const key = arg.slice(0, eq);
        if (!IDENTIFIER_RE.test(key)) throw configError(`Invalid variable name: ${key}`);
        vars.set(key, arg.slice(eq + 1));
        exported.add(key);
      } else {
        if (!IDENTIFIER_RE.test(arg)) throw configError(`Invalid variable name: ${arg}`);
        if (!vars.has(arg)) vars.set(arg, "");
        exported.add(arg);
      }
    }
    return { exitShell: false, status: 0 };
  }
  if (name === "unset") {
    if (words.length < 2) throw configError("Usage: unset NAME...");
    for (const key of words.slice(1)) {
      if (!IDENTIFIER_RE.test(key)) throw configError(`Invalid variable name: ${key}`);
      vars.delete(key);
      exported.delete(key);
    }
    return { exitShell: false, status: 0 };
  }
  if (name === "alias") {
    if (words.length === 1) {
      for (const key of Array.from(aliases.keys()).sort()) {
        sys.writeOut(`alias ${key}='${aliases.get(key).join(" ")}'\n`);
      }
      return { exitShell: false, status: 0 };
    }
    if (words.length !== 2) throw unavailableError("alias NAME='managed invocation'");
    const eq = words[1].indexOf("=");
    if (eq <= 0) throw unavailableError("alias NAME='managed invocation'");
    const key = words[1].slice(0, eq);
    const body = words[1].slice(eq + 1).trim();
    if (!IDENTIFIER_RE.test(key) || !body) throw unavailableError("alias NAME='managed invocation'");
    const parsed = parseLine(body);
    if (
      parsed.items.length !== 1 ||
      (parsed.items[0].stages && parsed.items[0].stages.length !== 1) ||
      parsed.items[0].command.wordParts.length === 0
    ) {
      throw unavailableError("alias NAME='managed invocation'");
    }
    aliases.set(
      key,
      parsed.items[0].command.wordParts.map((parts) => expandWord(parts, lookupVar))
    );
    return { exitShell: false, status: 0 };
  }
  if (name === "unalias") {
    if (words.length < 2) throw configError("Usage: unalias NAME...");
    for (const key of words.slice(1)) {
      if (!aliases.delete(key)) throw unavailableError(`Alias not found: ${key}`);
    }
    return { exitShell: false, status: 0 };
  }
  if (name === "ps") {
    if (words.length !== 1) throw configError("ps does not accept arguments");
    displayPs();
    return { exitShell: false, status: 0 };
  }
  if (name === "kill") {
    if (words.length !== 2 || !/^[0-9]+$/.test(words[1])) {
      throw configError("Usage: kill <positive PID>; signals such as -9 are not supported");
    }
    const pid = Number(words[1]);
    if (!Number.isSafeInteger(pid) || pid <= 0) {
      throw configError("Usage: kill <positive PID>; signals such as -9 are not supported");
    }
    const accepted = sys.kill(pid);
    sys.writeOut(`kill: ${pid}${accepted ? " stop request accepted" : " process already ended"}\n`);
    return { exitShell: false, status: 0 };
  }
  if (name === "jobs") {
    if (words.length !== 1) throw configError("jobs does not accept arguments");
    displayJobs();
    return { exitShell: false, status: 0 };
  }
  if (name === "wait") {
    return { exitShell: false, status: waitJobs(words) };
  }
  if (name === "runtime") {
    if (words.length === 2 && words[1] === "list") {
      displayRuntimes();
      return { exitShell: false, status: 0 };
    }
    if (words.length === 2 && words[1] === "refresh") {
      refreshRuntimes();
      return { exitShell: false, status: 0 };
    }
    throw configError("Usage: runtime list | runtime refresh");
  }
  return { exitShell: false, status: 0 };
}

function parseTshScriptArgs(args) {
  if (args.length === 0) {
    throw configError("tsh script mode requires a file or -c <cmd>");
  }
  if (args[0] === "-c") {
    if (args.length !== 2) {
      throw configError("tsh -c requires exactly one command string");
    }
    return ["tbox:script", "-c", args[1]];
  }
  let fileIdx = 0;
  if (args[0] === "--") {
    if (args.length < 2) {
      throw configError("tsh -- requires a script file");
    }
    fileIdx = 1;
  } else if (args[0].startsWith("-")) {
    throw configError(`Unknown tsh option: ${args[0]}`);
  }
  const resolved = sys.resolvePath(cwd, args[fileIdx]);
  return ["tbox:script", "--file", resolved, ...args.slice(fileIdx + 1)];
}

function resolveShebangCommand(words, cmd, isAsync) {
  if (isAsync) throw unavailableError("Managed script execution requires the foreground");
  const sb = sys.resolveShebang(cwd, words[0]);
  const interp = String(sb.interpreter);
  const realPath = String(sb.path);
  const rest = words.slice(1);
  if (interp === "tsh") {
    return buildRequest(shellRuntime, ["tbox:script", "--file", realPath, ...rest], bootClasspath, cmd);
  }
  if (interp === "js") {
    return buildRequest(shellRuntime, [":js", realPath, ...rest], [], cmd);
  }
  if (interp === "python" || interp === "python3") {
    return buildRequest(shellRuntime, [":python", realPath, ...rest], [], cmd);
  }
  throw unavailableError(`Unsupported script interpreter in shebang: ${interp}`);
}

function resolveManagedCommand(words, cmd, isAsync) {
  const first = words[0];

  if (first === "tbox") {
    if (words.length < 2) throw configError("Usage: tbox <ps|top|tsh|shutdown> [args...]");
    return resolveManagedCommand(["tbox:" + words[1], ...words.slice(2)], cmd, isAsync);
  }

  if (first === "tsh" && words.length > 1) {
    if (isAsync) {
      throw unavailableError("tsh scripts require the foreground");
    }
    return buildRequest(shellRuntime, parseTshScriptArgs(words.slice(1)), bootClasspath, cmd);
  }

  if (
    first === "tsh" ||
    first === "tbox:tsh" ||
    first === "js:tsh" ||
    first === "esh" ||
    first === "js:esh"
  ) {
    if (words.length !== 1) throw configError(`${first} does not accept arguments`);
    if (cmd.redirected) {
      throw unavailableError("Terminal lifecycle targets do not support output redirection");
    }
    if (isAsync) {
      throw unavailableError("Nested tsh requires terminal input; background nested tsh is not supported");
    }
    return buildRequest(shellRuntime, ["tbox:tsh"], bootClasspath, cmd);
  }

  if (first === "top" || first === "tbox:top") {
    if (isAsync) throw unavailableError("top requires the foreground");
    return buildRequest(shellRuntime, ["tbox:top", ...words.slice(1)], bootClasspath, cmd);
  }

  if (first === "tbox:ps" || (first === "ps" && cmd.redirected)) {
    if (isAsync) throw unavailableError("ps requires the foreground");
    return buildRequest(shellRuntime, ["tbox:ps", ...words.slice(1)], bootClasspath, cmd);
  }

  if (first === "tbox:echo" || (first === "echo" && cmd.redirected)) {
    if (isAsync) throw unavailableError("echo requires the foreground");
    return buildRequest(shellRuntime, ["tbox:echo", ...words.slice(1)], bootClasspath, cmd);
  }

  if (first === "tbox:pwd" || (first === "pwd" && cmd.redirected)) {
    if (isAsync) throw unavailableError("pwd requires the foreground");
    return buildRequest(shellRuntime, ["tbox:pwd", ...words.slice(1)], bootClasspath, cmd);
  }

  if (first === "tbox:shutdown") {
    if (words.length !== 1) throw configError("shutdown does not accept arguments");
    if (cmd.redirected) {
      throw unavailableError("Terminal lifecycle targets do not support output redirection");
    }
    if (isAsync) throw unavailableError("shutdown requires the foreground");
    return buildRequest(shellRuntime, ["tbox:shutdown"], bootClasspath, cmd);
  }

  if (first.startsWith("./") || first.startsWith("../") || first.startsWith("/")) {
    return resolveShebangCommand(words, cmd, isAsync);
  }

  if (first === "js") {
    if (isAsync) throw unavailableError("JavaScript commands require the foreground");
    return buildRequest(shellRuntime, [":js", ...words.slice(1)], [], cmd);
  }

  if (first === "wasm") {
    if (isAsync) throw unavailableError("WebAssembly commands require the foreground");
    return buildRequest(shellRuntime, [":wasm", ...words.slice(1)], [], cmd);
  }

  if (COREUTILS_APPLETS.has(first)) {
    if (isAsync) throw unavailableError(`${first} requires the foreground`);
    const cuPath = sys.coreutilsPath();
    if (!cuPath) {
      throw unavailableError(
        `COMMAND_NOT_AVAILABLE: ${first} requires GraalWasm and share/wasm/coreutils.wasm`
      );
    }
    return buildRequest(shellRuntime, [":wasm", cuPath, first, ...words.slice(1)], [], cmd);
  }

  if (first === "python" || first === "python3") {
    if (isAsync) throw unavailableError("Python commands require the foreground");
    if (cmd.redirected && words.length === 1) {
      throw unavailableError("The Python REPL does not support output redirection");
    }
    if (words.length > 1) {
      const entry = words[1];
      if (entry === "--version") {
        if (words.length !== 2) throw configError("python --version does not accept arguments");
      } else if (entry === "-c") {
        if (words.length < 3) throw configError("python -c requires code");
      } else if (entry.startsWith("-")) {
        throw configError(`Unsupported managed Python option: ${entry}`);
      } else if (entry.length === 0) {
        throw configError("Python script path must not be empty");
      }
    }
    return buildRequest(shellRuntime, [":python", ...words.slice(1)], [], cmd);
  }

  let runtime = shellRuntime;
  let w = [...words];
  if (w[0] === "runat") {
    if (w.length === 2 && w[1] === "--list") {
      if (isAsync) throw unavailableError("Builtin cannot run in background");
      if (cmd.redirected) throw unavailableError("Builtin output redirection is not supported");
      displayRuntimes();
      return null;
    }
    if (w.length < 3) throw unavailableError("runat requires runtime and command");
    runtime = w[1];
    w = w.slice(2);
    if (runtime === "wasm" || runtime === "wasm-wasi") {
      if (isAsync) throw unavailableError("WebAssembly commands require the foreground");
      if (w[0] === "wasm") w = w.slice(1);
      if (w.length === 0) throw unavailableError("Missing WebAssembly module path");
      return buildRequest(shellRuntime, [":wasm", ...w], [], cmd);
    }
    const javaForm = w[0] === "java";
    if (javaForm) w = w.slice(1);
    if (w.length === 0) throw unavailableError("Missing Java entry");
    if (!javaForm && w[0] === "python") throw configError("Python does not support runat");
    if (!javaForm && w[0] === "js") throw configError("JavaScript does not support runat");
    if (!javaForm && w[0] === "wasm") throw configError("Use runat wasm-wasi <module.wasm> ...");
    for (let i = 0; i < w.length; ) {
      const opt = w[i];
      if (opt.startsWith(JAVA_HOME_OPTION) || opt === "--java.JavaHome") {
        throw configError("runat and JavaHome cannot select a runtime in the same invocation");
      }
      if ((opt === "-cp" || opt === "-classpath") && i + 1 < w.length) {
        i += 2;
        continue;
      }
      if (opt === ":js") throw unavailableError("Use the managed js command");
      if (opt === ":python") throw unavailableError("Use the managed python command");
      if (opt === ":wasm") throw unavailableError("Use the managed wasm command");
      break;
    }
    w = ["java", ...w];
  }

  if (w[0] === "javac" || w[0] === "javap" || w[0] === "jar" || w[0] === "javadoc") {
    return buildRequest(runtime, w, bootClasspath, cmd);
  }

  if (w[0] !== "java") {
    throw unavailableError(`COMMAND_NOT_AVAILABLE: No managed command: ${w[0]}`);
  }
  w = w.slice(1);
  if (w.length === 0) throw unavailableError("Missing Java entry");

  let cp = bootClasspath;
  let explicitCp = false;
  let javaHome = null;
  while (w.length > 0) {
    const opt = w[0];
    if (opt.startsWith(JAVA_HOME_OPTION) || opt === "--java.JavaHome") {
      if (!opt.startsWith(JAVA_HOME_OPTION) || opt.length === JAVA_HOME_OPTION.length) {
        throw configError("JavaHome requires --java.JavaHome=<non-empty path>");
      }
      if (javaHome !== null) throw configError("Duplicate JavaHome option");
      javaHome = w.shift();
    } else if (opt === "-cp" || opt === "-classpath") {
      if (explicitCp) throw unavailableError("Duplicate classpath option");
      if (w.length < 3) throw unavailableError("Missing classpath or entry");
      w.shift();
      const rawCp = w.shift();
      explicitCp = true;
      cp = rawCp.split(":").map((part) => sys.resolvePath(cwd, part || "."));
    } else {
      break;
    }
  }
  if (w.length === 0) throw unavailableError("Missing Java entry");
  if (w[0] === ":js") throw unavailableError("Use the managed js command");
  if (w[0] === ":python") throw unavailableError("Use the managed python command");
  if (w[0] === ":wasm") throw unavailableError("Use the managed wasm command");

  let argv;
  if (w[0] === "-version") {
    if (w.length !== 1) {
      throw configError("-version does not accept an application entry or arguments");
    }
    argv = w;
    cp = [];
  } else if (w[0].startsWith("-") && w[0] !== "-jar") {
    throw configError(`Unsupported managed Java option: ${w[0]}`);
  } else {
    if (w[0].endsWith(".jar")) w = ["-jar", ...w];
    if (w[0] === "-jar") {
      if (w.length < 2) throw unavailableError("Missing JAR path");
      w[1] = sys.resolvePath(cwd, w[1]);
      argv = w;
      cp = [];
    } else {
      argv = w;
    }
  }
  if (javaHome !== null) argv = [javaHome, ...argv];
  return buildRequest(runtime, argv, cp, cmd);
}

function resolveStageCommand(stage, isLastStage) {
  const rawWords = stage.wordParts.map((parts) => expandWord(parts, lookupVar));
  const words = expandAliases(rawWords);
  if (words.length === 0) {
    throw configError("Empty pipeline stage");
  }
  const resolvedCmd = {
    words,
    stdout: stage.stdout
      ? { path: expandWord(stage.stdout.pathParts, lookupVar), append: stage.stdout.append }
      : null,
    stderr: stage.stderr
      ? { path: expandWord(stage.stderr.pathParts, lookupVar), append: stage.stderr.append }
      : null,
    redirected: stage.redirected,
  };
  if (resolvedCmd.stdout && !resolvedCmd.stdout.path) {
    throw configError("Redirection path must not be empty");
  }
  if (resolvedCmd.stderr && !resolvedCmd.stderr.path) {
    throw configError("Redirection path must not be empty");
  }
  if (!isLastStage && resolvedCmd.redirected) {
    throw configError("Only the last pipeline stage may redirect output");
  }
  const first = words[0];
  if (STATEFUL_BUILTINS.has(first)) {
    throw configError(`Stateful builtin cannot run in a pipeline: ${first}`);
  }
  if (first === "echo") {
    return buildRequest(shellRuntime, ["tbox:echo", ...words.slice(1)], bootClasspath, resolvedCmd);
  }
  if (first === "pwd") {
    return buildRequest(shellRuntime, ["tbox:pwd", ...words.slice(1)], bootClasspath, resolvedCmd);
  }
  if (first === "ps") {
    if (words.length !== 1) throw configError("ps does not accept arguments");
    return buildRequest(shellRuntime, ["tbox:ps"], bootClasspath, resolvedCmd);
  }
  if (first === "tsh" && words.length > 1) {
    return buildRequest(shellRuntime, parseTshScriptArgs(words.slice(1)), bootClasspath, resolvedCmd);
  }
  if (
    first === "tsh" ||
    first === "tbox:tsh" ||
    first === "js:tsh" ||
    first === "esh" ||
    first === "js:esh" ||
    first === "tbox:shutdown" ||
    first === "top" ||
    first === "tbox:top"
  ) {
    throw configError(`Terminal lifecycle target cannot run in a pipeline: ${first}`);
  }
  const req = resolveManagedCommand(words, resolvedCmd, false);
  if (req === null) {
    throw configError(`Builtin cannot run in a pipeline: ${first}`);
  }
  return req;
}

while (true) {
  const input = sys.readLine("tsh> ");
  if (input.eof) break;
  if (input.interrupted) {
    sys.writeOut("\n");
    continue;
  }
  const line = input.text.trim();
  if (!line) continue;
  try {
    const ast = parseLine(line);
    let shouldExit = false;
    let prevConnector = null;
    for (const item of ast.items) {
      if (prevConnector === "&&" && lastStatus !== 0) {
        prevConnector = item.connector;
        continue;
      }
      if (prevConnector === "||" && lastStatus === 0) {
        prevConnector = item.connector;
        continue;
      }
      try {
        const stages = item.stages || [item.command];
        if (stages.length > 1) {
          if (item.isAsync) {
            throw configError("Background pipelines (&) are not supported in M1");
          }
          const stageRequests = [];
          for (let sIdx = 0; sIdx < stages.length; sIdx++) {
            stageRequests.push(resolveStageCommand(stages[sIdx], sIdx === stages.length - 1));
          }
          const handle = sys.startPipeline({
            stages: stageRequests,
            stdinBytes: null,
            stdoutMode: "inherit",
            stderrMode: "inherit",
            maxCaptureBytes: 16 * 1024 * 1024,
            foreground: true,
          });
          const res = handle.waitResult();
          if (res.error) {
            const errMsg = res.message ? String(res.message) : String(res.error);
            if (errMsg.includes("SOURCE_CLOSED: caller stopped")) {
              throw new Error(errMsg);
            }
            sys.writeErr(`COMMAND_FAILED: ${res.error}${res.message ? ": " + res.message : ""}\n`);
            lastStatus = 1;
          } else {
            lastStatus = Number(res.exitCode ?? 0);
          }
          prevConnector = item.connector;
          continue;
        }
        const rawWords = item.command.wordParts.map((parts) => expandWord(parts, lookupVar));
        const words = expandAliases(rawWords);
        if (words.length === 0) {
          prevConnector = item.connector;
          continue;
        }
        const resolvedCmd = {
          words,
          stdout: item.command.stdout
            ? { path: expandWord(item.command.stdout.pathParts, lookupVar), append: item.command.stdout.append }
            : null,
          stderr: item.command.stderr
            ? { path: expandWord(item.command.stderr.pathParts, lookupVar), append: item.command.stderr.append }
            : null,
          redirected: item.command.redirected,
        };
        if (resolvedCmd.stdout && !resolvedCmd.stdout.path) {
          throw configError("Redirection path must not be empty");
        }
        if (resolvedCmd.stderr && !resolvedCmd.stderr.path) {
          throw configError("Redirection path must not be empty");
        }
        if (
          BUILTINS.has(words[0]) &&
          !((words[0] === "ps" || words[0] === "echo" || words[0] === "pwd") && resolvedCmd.redirected)
        ) {
          const res = runBuiltin(words, resolvedCmd, item.isAsync);
          lastStatus = res.status;
          if (res.exitShell) {
            shouldExit = true;
            break;
          }
          prevConnector = item.connector;
          continue;
        }
        const request = resolveManagedCommand(words, resolvedCmd, item.isAsync);
        if (request === null) {
          lastStatus = 0;
          prevConnector = item.connector;
          continue;
        }
        const pid = sys.spawn(request);
        if (item.isAsync) {
          const jobId = nextJobId++;
          backgroundJobs.set(Number(pid), {
            jobId,
            pid: Number(pid),
            command: words.join(" "),
          });
          sys.writeOut(`[${jobId}] ${pid}\n`);
          lastStatus = 0;
        } else {
          const outcome = sys.waitOutcome(pid);
          lastStatus = outcomeStatus(outcome);
        }
      } catch (itemFailure) {
        const message = String(itemFailure && itemFailure.message ? itemFailure.message : itemFailure);
        if (message.includes("SOURCE_CLOSED: caller stopped")) throw itemFailure;
        lastStatus = 1;
        sys.writeErr(`COMMAND_FAILED: ${message}\n`);
      }
      prevConnector = item.connector;
    }
    if (shouldExit) break;
  } catch (failure) {
    const message = String(failure && failure.message ? failure.message : failure);
    if (message.includes("SOURCE_CLOSED: caller stopped")) break;
    lastStatus = 1;
    sys.writeErr(`COMMAND_FAILED: ${message}\n`);
  }
}
