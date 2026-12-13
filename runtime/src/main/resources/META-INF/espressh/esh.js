import * as jvk from "jvk:shell";
import * as path from "node:path";

const BUILTINS = new Set([
  "cd",
  "pwd",
  "echo",
  "set",
  "export",
  "alias",
  "ps",
  "kill",
  "exit",
]);

const JAVA_HOME_OPTION = "--java.JavaHome=";
const IDENTIFIER_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;

let cwd = jvk.initialCwd();
const initialEnvObj = jvk.initialEnv();
const vars = new Map();
const exported = new Set();
for (const key of Object.keys(initialEnvObj)) {
  vars.set(key, String(initialEnvObj[key]));
  exported.add(key);
}
const aliases = new Map();
const bootClasspath = Array.from(jvk.bootClasspath());
const shellRuntime = jvk.runtimeId();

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
  err.espresshError = true;
  return err;
}

function unavailableError(message) {
  const err = new Error(message);
  err.espresshError = true;
  return err;
}

function tokenize(line) {
  const tokens = [];
  let current = "";
  let inToken = false;
  let quote = null;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (quote === "'") {
      if (ch === "'") {
        quote = null;
      } else {
        current += ch;
      }
      continue;
    }
    if (quote === '"') {
      if (ch === '"') {
        quote = null;
      } else if (ch === "\\") {
        if (i + 1 >= line.length) throw configError("Unterminated quote or escape");
        const next = line[++i];
        if (next === '"' || next === "\\" || next === "$" || next === "`") {
          current += next;
        } else {
          current += "\\" + next;
        }
      } else {
        current += ch;
      }
      continue;
    }
    if (ch === " " || ch === "\t") {
      if (inToken) {
        tokens.push({ text: current, quoted: false });
        current = "";
        inToken = false;
      }
      continue;
    }
    if (ch === "'") {
      quote = "'";
      inToken = true;
      continue;
    }
    if (ch === '"') {
      quote = '"';
      inToken = true;
      continue;
    }
    if (ch === "\\") {
      if (i + 1 >= line.length) throw configError("Unterminated quote or escape");
      current += line[++i];
      inToken = true;
      continue;
    }
    if (ch === "&" && !inToken && i + 1 === line.length) {
      tokens.push({ op: "&" });
      continue;
    }
    if ((ch === ">" || (ch === "2" && line[i + 1] === ">")) && !inToken) {
      let op = "";
      if (ch === "2") {
        op = "2>";
        i++;
      } else {
        op = ">";
      }
      if (line[i + 1] === ">") {
        op += ">";
        i++;
      }
      tokens.push({ op });
      continue;
    }
    current += ch;
    inToken = true;
  }
  if (quote !== null) throw configError("Unterminated quote or escape");
  if (inToken) tokens.push({ text: current, quoted: false });
  return tokens;
}

function parseInvocation(line) {
  const tokens = tokenize(line);
  const words = [];
  let background = false;
  let stdout = null;
  let stderr = null;
  for (let i = 0; i < tokens.length; i++) {
    const tok = tokens[i];
    if (tok.op === "&") {
      if (i !== tokens.length - 1) throw configError("Unexpected &");
      background = true;
      continue;
    }
    if (tok.op === ">" || tok.op === ">>" || tok.op === "2>" || tok.op === "2>>") {
      if (i + 1 >= tokens.length || tokens[i + 1].op) {
        throw configError(`Missing redirection path after ${tok.op}`);
      }
      const target = tokens[++i].text;
      if (!target) throw configError("Redirection path must not be empty");
      const append = tok.op.endsWith(">>");
      if (tok.op.startsWith("2")) {
        if (stderr !== null) throw configError("Duplicate stderr redirection");
        stderr = { path: target, append };
      } else {
        if (stdout !== null) throw configError("Duplicate stdout redirection");
        stdout = { path: target, append };
      }
      continue;
    }
    words.push(tok.text);
  }
  return { words, background, stdout, stderr, redirected: stdout !== null || stderr !== null };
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

function buildRequest(runtimeId, argv, classpath, invocation) {
  const env = currentEnvSnapshot();
  return {
    runtimeId,
    argv,
    cwd,
    environmentKeys: env.keys,
    environmentValues: env.values,
    classpath,
    stdoutPath: invocation.stdout ? jvk.resolvePath(cwd, invocation.stdout.path) : null,
    stdoutAppend: invocation.stdout ? invocation.stdout.append : false,
    stderrPath: invocation.stderr ? jvk.resolvePath(cwd, invocation.stderr.path) : null,
    stderrAppend: invocation.stderr ? invocation.stderr.append : false,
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

const TERMINAL_STATES = new Set(["EXITED", "FAILED", "CANCELLED"]);

function displayPs() {
  const rows = Array.from(jvk.processList());
  let out = "PID\tPPID\tVT\tSTATE\tRUNTIME\tCOMMAND\n";
  for (const row of rows) {
    if (TERMINAL_STATES.has(row.state)) continue;
    const vt = Number(row.terminalId) >= 0 ? String(row.terminalId) : "-";
    out += `${row.pid}\t${row.parentPid}\t${vt}\t${row.state}\t${row.runtimeId}\t${row.command}\n`;
  }
  jvk.writeOut(out);
}

function displayRuntimes() {
  const info = jvk.runtimeList();
  let out = `Host Java: ${info.hostVersion} (${info.hostJavaHome})\n`;
  out += `Espresso: ${info.espressoVersion}\n`;
  const list = Array.from(info.runtimes);
  for (const rt of list) {
    const active = rt.id === shellRuntime ? "*" : " ";
    out += `${active} ${rt.id}\t${rt.version}\t${rt.vendor}\t${rt.javaHome}\n`;
  }
  jvk.writeOut(out);
}

function confirmShutdown() {
  while (true) {
    jvk.writeOut("Shut down Espressh and stop all running programs? [Y/n] ");
    const reply = jvk.readLine();
    if (reply.eof) return false;
    if (reply.interrupted) {
      jvk.writeOut("\n");
      return false;
    }
    const answer = reply.text.trim().toLowerCase();
    if (answer === "" || answer === "y") return true;
    if (answer === "n") return false;
  }
}

function runBuiltin(words, invocation) {
  const cmd = words[0];
  if (invocation.background) throw unavailableError("Builtin cannot run in background");
  if (invocation.redirected) throw unavailableError("Builtin output redirection is not supported");

  if (cmd === "exit") {
    if (words.length !== 1) throw configError("exit does not accept arguments");
    if (!jvk.terminalState().root || jvk.tryCloseTerminal()) return true;
    if (confirmShutdown()) {
      jvk.requestShutdown();
      return true;
    }
    return false;
  }
  if (cmd === "pwd") {
    jvk.writeOut(cwd + "\n");
    return false;
  }
  if (cmd === "echo") {
    jvk.writeOut(words.slice(1).join(" ") + "\n");
    return false;
  }
  if (cmd === "cd") {
    if (words.length > 2) throw configError("cd takes at most one directory");
    const target = words.length === 1 ? (vars.get("HOME") || jvk.initialCwd()) : words[1];
    cwd = jvk.resolveDirectory(cwd, target);
    return false;
  }
  if (cmd === "set") {
    if (words.length === 1) {
      jvk.writeOut(displayVariables(false));
      return false;
    }
    for (const arg of words.slice(1)) {
      const eq = arg.indexOf("=");
      if (eq <= 0) throw configError("set NAME=VALUE");
      const name = arg.slice(0, eq);
      if (!IDENTIFIER_RE.test(name)) throw configError(`Invalid variable name: ${name}`);
      vars.set(name, arg.slice(eq + 1));
    }
    return false;
  }
  if (cmd === "export") {
    if (words.length === 1 || (words.length === 2 && words[1] === "-p")) {
      jvk.writeOut(displayVariables(true));
      return false;
    }
    for (const arg of words.slice(1)) {
      const eq = arg.indexOf("=");
      if (eq > 0) {
        const name = arg.slice(0, eq);
        if (!IDENTIFIER_RE.test(name)) throw configError(`Invalid variable name: ${name}`);
        vars.set(name, arg.slice(eq + 1));
        exported.add(name);
      } else {
        if (!IDENTIFIER_RE.test(arg)) throw configError(`Invalid variable name: ${arg}`);
        if (!vars.has(arg)) vars.set(arg, "");
        exported.add(arg);
      }
    }
    return false;
  }
  if (cmd === "alias") {
    if (words.length === 1) {
      for (const name of Array.from(aliases.keys()).sort()) {
        jvk.writeOut(`alias ${name}='${aliases.get(name).join(" ")}'\n`);
      }
      return false;
    }
    if (words.length !== 2) throw unavailableError("alias NAME='managed invocation'");
    const eq = words[1].indexOf("=");
    if (eq <= 0) throw unavailableError("alias NAME='managed invocation'");
    const name = words[1].slice(0, eq);
    const body = words[1].slice(eq + 1).trim();
    if (!IDENTIFIER_RE.test(name) || !body) throw unavailableError("alias NAME='managed invocation'");
    const bodyWords = parseInvocation(body).words;
    if (bodyWords.length === 0) throw unavailableError("alias NAME='managed invocation'");
    aliases.set(name, bodyWords);
    return false;
  }
  if (cmd === "ps") {
    if (words.length !== 1) throw configError("ps does not accept arguments");
    displayPs();
    return false;
  }
  if (cmd === "kill") {
    if (words.length !== 2 || !/^[0-9]+$/.test(words[1])) {
      throw configError("Usage: kill <positive PID>; signals such as -9 are not supported");
    }
    const pid = Number(words[1]);
    if (!Number.isSafeInteger(pid) || pid <= 0) {
      throw configError("Usage: kill <positive PID>; signals such as -9 are not supported");
    }
    const accepted = jvk.kill(pid);
    jvk.writeOut(`kill: ${pid}${accepted ? " stop request accepted" : " process already ended"}\n`);
    return false;
  }
  return false;
}

function resolveManagedCommand(words, invocation) {
  const first = words[0];

  if (first === "esh" || first === "js:esh") {
    if (words.length !== 1) throw configError("esh does not accept arguments");
    if (invocation.redirected) throw unavailableError("Terminal lifecycle targets do not support output redirection");
    if (invocation.background) throw unavailableError("Nested esh requires terminal input; background nested esh is not supported");
    return buildRequest(shellRuntime, ["js:esh"], bootClasspath, invocation);
  }

  if (first === "js") {
    if (invocation.background) throw unavailableError("JavaScript commands require the foreground");
    return buildRequest(shellRuntime, [":js", ...words.slice(1)], [], invocation);
  }

  if (first === "python") {
    if (invocation.background) throw unavailableError("Python commands require the foreground");
    if (invocation.redirected && words.length === 1) {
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
    return buildRequest(shellRuntime, [":python", ...words.slice(1)], [], invocation);
  }

  let runtime = shellRuntime;
  let w = [...words];
  if (w[0] === "runat") {
    if (w.length === 2 && w[1] === "--list") {
      if (invocation.background) throw unavailableError("Builtin cannot run in background");
      if (invocation.redirected) throw unavailableError("Builtin output redirection is not supported");
      displayRuntimes();
      return null;
    }
    if (w.length < 3) throw unavailableError("runat requires runtime and command");
    runtime = w[1];
    w = w.slice(2);
    const javaForm = w[0] === "java";
    if (javaForm) w = w.slice(1);
    if (w.length === 0) throw unavailableError("Missing Java entry");
    if (!javaForm && w[0] === "python") throw configError("Python does not support runat");
    if (!javaForm && w[0] === "js") throw configError("JavaScript does not support runat");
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
      break;
    }
    w = ["java", ...w];
  }

  if (w[0] === "javac" || w[0] === "javap" || w[0] === "jar" || w[0] === "javadoc") {
    return buildRequest(runtime, w, bootClasspath, invocation);
  }

  const javaForm = w[0] === "java";
  if (!javaForm) {
    throw unavailableError(`No managed command: ${w[0]}`);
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
      cp = rawCp.split(":").map((part) => jvk.resolvePath(cwd, part || "."));
    } else {
      break;
    }
  }
  if (w.length === 0) throw unavailableError("Missing Java entry");
  if (w[0] === ":js") throw unavailableError("Use the managed js command");
  if (w[0] === ":python") throw unavailableError("Use the managed python command");

  let argv;
  if (w[0] === "-version") {
    if (w.length !== 1) throw configError("-version does not accept an application entry or arguments");
    argv = w;
    cp = [];
  } else if (w[0].startsWith("-") && w[0] !== "-jar") {
    throw configError(`Unsupported managed Java option: ${w[0]}`);
  } else {
    if (w[0].endsWith(".jar")) w = ["-jar", ...w];
    if (w[0] === "-jar") {
      if (w.length < 2) throw unavailableError("Missing JAR path");
      w[1] = jvk.resolvePath(cwd, w[1]);
      argv = w;
      cp = [];
    } else {
      argv = w;
    }
  }
  if (javaHome !== null) argv = [javaHome, ...argv];
  return buildRequest(runtime, argv, cp, invocation);
}

while (true) {
  jvk.writeOut("esh> ");
  const input = jvk.readLine();
  if (input.eof) break;
  if (input.interrupted) {
    jvk.writeOut("\n");
    continue;
  }
  const line = input.text.trim();
  if (!line) continue;
  try {
    const invocation = parseInvocation(line);
    if (invocation.words.length === 0) continue;
    const words = expandAliases(invocation.words);
    if (words.length === 0) continue;
    if (BUILTINS.has(words[0])) {
      const shouldExit = runBuiltin(words, invocation);
      if (shouldExit) break;
      continue;
    }
    const request = resolveManagedCommand(words, invocation);
    if (request === null) continue;
    const pid = jvk.spawn(request);
    if (!invocation.background) {
      const outcome = jvk.waitOutcome(pid);
      if (outcome.state === "FAILED") {
        const err = outcome.error || "START_FAILED";
        const msg = outcome.message || "";
        jvk.writeErr(`COMMAND_FAILED: ${err}${msg ? ": " + msg : ""}\n`);
      }
    }
  } catch (failure) {
    const message = String(failure && failure.message ? failure.message : failure);
    if (message.includes("SOURCE_CLOSED: caller stopped")) break;
    jvk.writeErr(`COMMAND_FAILED: ${message}\n`);
  }
}
