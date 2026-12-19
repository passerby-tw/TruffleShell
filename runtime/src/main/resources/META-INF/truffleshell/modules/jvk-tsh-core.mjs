/**
 * Internal sealed core module for Role.TSH_SCRIPT (M2-SPEC §1–§4).
 * Consumes the one-shot "script" bridge from jvk:_bootstrap before sealing.
 * Public exports are re-exported exclusively through the bare "tsh" module.
 */

import { __get } from "jvk:_bootstrap";
import { parseLine, parseTemplate, expandWord } from "tsh:parser";

const bridge = __get("script");

const RAW_SYMBOL = Symbol("tsh.raw");

const STATEFUL_OR_FORBIDDEN = new Set([
  "cd",
  "set",
  "export",
  "unset",
  "alias",
  "unalias",
  "kill",
  "shutdown",
  "jobs",
  "wait",
  "runtime",
  "exit",
  "top",
  "esh",
  "js:esh",
  "js:tsh",
  "tbox:tsh",
  "tbox:top",
  "tbox:shutdown",
  "tbox:init",
  "js:init",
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

const JAVA_HOME_OPTION = "--java.JavaHome=";
const bootClasspath = Array.from(bridge.bootClasspath());
const shellRuntime = String(bridge.runtimeId());
const scriptArgs = Object.freeze(Array.from(bridge.scriptArgs()).map(String));
const scriptPathValue = String(bridge.scriptPath());
let scriptCwd = String(bridge.initialCwd());
const scriptEnv = {};
{
  const initEnv = bridge.initialEnv();
  for (const key of Object.keys(initEnv)) {
    scriptEnv[key] = String(initEnv[key]);
  }
}

function configError(message) {
  const err = new Error(message.startsWith("CONFIG_ERROR:") ? message : `CONFIG_ERROR: ${message}`);
  err.code = "CONFIG_ERROR";
  return err;
}

function unavailableError(message) {
  const err = new Error(
    message.startsWith("COMMAND_NOT_AVAILABLE:") ? message : `COMMAND_NOT_AVAILABLE: ${message}`
  );
  err.code = "COMMAND_NOT_AVAILABLE";
  return err;
}

function encodeUtf8(str) {
  const s = String(str);
  const out = [];
  for (let i = 0; i < s.length; i++) {
    let cp = s.charCodeAt(i);
    if (cp >= 0xd800 && cp <= 0xdbff && i + 1 < s.length) {
      const next = s.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        cp = ((cp - 0xd800) << 10) + (next - 0xdc00) + 0x10000;
        i++;
      } else {
        cp = 0xfffd;
      }
    } else if (cp >= 0xdc00 && cp <= 0xdfff) {
      cp = 0xfffd;
    }
    if (cp < 0x80) {
      out.push(cp);
    } else if (cp < 0x800) {
      out.push(0xc0 | (cp >> 6), 0x80 | (cp & 0x3f));
    } else if (cp < 0x10000) {
      out.push(0xe0 | (cp >> 12), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
    } else {
      out.push(
        0xf0 | (cp >> 18),
        0x80 | ((cp >> 12) & 0x3f),
        0x80 | ((cp >> 6) & 0x3f),
        0x80 | (cp & 0x3f)
      );
    }
  }
  return new Uint8Array(out);
}

/** RFC 3629 UTF-8 decoder: replaces invalid/overlong/truncated byte sequences with U+FFFD. */
function decodeUtf8(bytes, start = 0, end = bytes.length) {
  let out = "";
  let i = start;
  while (i < end) {
    const b0 = bytes[i] & 0xff;
    if (b0 < 0x80) {
      out += String.fromCharCode(b0);
      i += 1;
    } else if (b0 >= 0xc2 && b0 <= 0xdf) {
      if (i + 1 >= end) {
        out += "\uFFFD";
        break;
      }
      const b1 = bytes[i + 1] & 0xff;
      if ((b1 & 0xc0) !== 0x80) {
        out += "\uFFFD";
        i += 1;
        continue;
      }
      out += String.fromCharCode(((b0 & 0x1f) << 6) | (b1 & 0x3f));
      i += 2;
    } else if (b0 >= 0xe0 && b0 <= 0xef) {
      if (i + 1 >= end) {
        out += "\uFFFD";
        break;
      }
      const b1 = bytes[i + 1] & 0xff;
      const minB1 = b0 === 0xe0 ? 0xa0 : 0x80;
      const maxB1 = b0 === 0xed ? 0x9f : 0xbf;
      if (b1 < minB1 || b1 > maxB1) {
        out += "\uFFFD";
        i += 1;
        continue;
      }
      if (i + 2 >= end) {
        out += "\uFFFD";
        break;
      }
      const b2 = bytes[i + 2] & 0xff;
      if ((b2 & 0xc0) !== 0x80) {
        out += "\uFFFD";
        i += 2;
        continue;
      }
      out += String.fromCharCode(((b0 & 0x0f) << 12) | ((b1 & 0x3f) << 6) | (b2 & 0x3f));
      i += 3;
    } else if (b0 >= 0xf0 && b0 <= 0xf4) {
      if (i + 1 >= end) {
        out += "\uFFFD";
        break;
      }
      const b1 = bytes[i + 1] & 0xff;
      const minB1 = b0 === 0xf0 ? 0x90 : 0x80;
      const maxB1 = b0 === 0xf4 ? 0x8f : 0xbf;
      if (b1 < minB1 || b1 > maxB1) {
        out += "\uFFFD";
        i += 1;
        continue;
      }
      if (i + 2 >= end) {
        out += "\uFFFD";
        break;
      }
      const b2 = bytes[i + 2] & 0xff;
      if ((b2 & 0xc0) !== 0x80) {
        out += "\uFFFD";
        i += 2;
        continue;
      }
      if (i + 3 >= end) {
        out += "\uFFFD";
        break;
      }
      const b3 = bytes[i + 3] & 0xff;
      if ((b3 & 0xc0) !== 0x80) {
        out += "\uFFFD";
        i += 3;
        continue;
      }
      const cp =
        (((b0 & 0x07) << 18) | ((b1 & 0x3f) << 12) | ((b2 & 0x3f) << 6) | (b3 & 0x3f)) - 0x10000;
      out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
      i += 4;
    } else {
      out += "\uFFFD";
      i += 1;
    }
  }
  return out;
}

function concatUint8Arrays(chunks) {
  let total = 0;
  for (const c of chunks) total += c.length;
  const out = new Uint8Array(total);
  let off = 0;
  for (const c of chunks) {
    out.set(c, off);
    off += c.length;
  }
  return out;
}

function copyProxyBytes(proxy) {
  const len = proxy ? Number(proxy.length) : 0;
  const out = new Uint8Array(len);
  for (let i = 0; i < len; i++) {
    out[i] = Number(proxy[i]) & 0xff;
  }
  return out;
}

function stripOneTrailingNewline(text) {
  if (text.endsWith("\r\n")) return text.slice(0, -2);
  if (text.endsWith("\n")) return text.slice(0, -1);
  return text;
}

function splitLines(text) {
  if (text.length === 0) return [];
  const lines = text.split(/\r?\n/);
  while (lines.length > 0 && lines[lines.length - 1] === "") {
    lines.pop();
  }
  return lines;
}

function mapStreamMode(mode) {
  if (mode === "piped") return "capture";
  if (mode === "inherit" || mode === "null") return mode;
  throw new TypeError(`Invalid stream mode: ${mode}`);
}

function validateStreamMode(mode) {
  if (mode !== "inherit" && mode !== "piped" && mode !== "null") {
    throw new TypeError(`Stream mode must be "inherit", "piped", or "null": ${mode}`);
  }
  return mode;
}

function buildRequest(runtimeId, argv, classpath, cwd, envMap, cmd) {
  const keys = Object.keys(envMap);
  const values = keys.map((k) => String(envMap[k]));
  return {
    runtimeId,
    argv,
    cwd,
    environmentKeys: keys,
    environmentValues: values,
    classpath,
    stdoutPath: cmd.stdout ? bridge.resolvePath(cwd, cmd.stdout.path) : null,
    stdoutAppend: Boolean(cmd.stdout && cmd.stdout.append),
    stderrPath: cmd.stderr ? bridge.resolvePath(cwd, cmd.stderr.path) : null,
    stderrAppend: Boolean(cmd.stderr && cmd.stderr.append),
  };
}

function parseTshScriptArgs(args, cwd) {
  if (args.length === 0) {
    throw configError("Interactive tsh cannot run inside a script or pipeline");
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
  const resolved = bridge.resolvePath(cwd, args[fileIdx]);
  return ["tbox:script", "--file", resolved, ...args.slice(fileIdx + 1)];
}

function resolveStageCommand(stage, isLastStage, cwd, envMap) {
  const lookup = (name) => (Object.prototype.hasOwnProperty.call(envMap, name) ? envMap[name] : "");
  const words = stage.wordParts.map((parts) => expandWord(parts, lookup));
  if (words.length === 0) {
    throw configError("Empty pipeline stage");
  }
  const resolvedCmd = {
    words,
    stdout: stage.stdout
      ? { path: expandWord(stage.stdout.pathParts, lookup), append: stage.stdout.append }
      : null,
    stderr: stage.stderr
      ? { path: expandWord(stage.stderr.pathParts, lookup), append: stage.stderr.append }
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
  if (STATEFUL_OR_FORBIDDEN.has(first)) {
    throw configError(`Command cannot run in a script or pipeline: ${first}`);
  }
  if (first === "echo") {
    return buildRequest(shellRuntime, ["tbox:echo", ...words.slice(1)], bootClasspath, cwd, envMap, resolvedCmd);
  }
  if (first === "pwd") {
    return buildRequest(shellRuntime, ["tbox:pwd", ...words.slice(1)], bootClasspath, cwd, envMap, resolvedCmd);
  }
  if (first === "ps") {
    if (words.length !== 1) throw configError("ps does not accept arguments");
    return buildRequest(shellRuntime, ["tbox:ps"], bootClasspath, cwd, envMap, resolvedCmd);
  }
  if (first === "tsh") {
    const argv = parseTshScriptArgs(words.slice(1), cwd);
    return buildRequest(shellRuntime, argv, bootClasspath, cwd, envMap, resolvedCmd);
  }

  // Controlled shebang dispatch for explicit paths (./, ../, /) — M2-SPEC §1.2.4, v0.2 §3.3
  if (first.startsWith("./") || first.startsWith("../") || first.startsWith("/")) {
    const sb = bridge.resolveShebang(cwd, first);
    const interp = String(sb.interpreter);
    const realPath = String(sb.path);
    const rest = words.slice(1);
    if (interp === "tsh") {
      return buildRequest(shellRuntime, ["tbox:script", "--file", realPath, ...rest], bootClasspath, cwd, envMap, resolvedCmd);
    }
    if (interp === "js") {
      return buildRequest(shellRuntime, [":js", realPath, ...rest], [], cwd, envMap, resolvedCmd);
    }
    if (interp === "python" || interp === "python3") {
      return buildRequest(shellRuntime, [":python", realPath, ...rest], [], cwd, envMap, resolvedCmd);
    }
    throw unavailableError(`Unsupported script interpreter in shebang: ${interp}`);
  }

  let w = words.slice();
  if (COREUTILS_APPLETS.has(w[0])) {
    const coreutils = bridge.coreutilsPath();
    if (!coreutils) {
      throw unavailableError(`WASI coreutils is not installed for command: ${w[0]}`);
    }
    return buildRequest(shellRuntime, [":wasm", coreutils, w[0], ...w.slice(1)], [], cwd, envMap, resolvedCmd);
  }
  if (w[0] === "js") {
    return buildRequest(shellRuntime, [":js", ...w.slice(1)], [], cwd, envMap, resolvedCmd);
  }
  if (w[0] === "python" || w[0] === "python3") {
    return buildRequest(shellRuntime, [":python", ...w.slice(1)], [], cwd, envMap, resolvedCmd);
  }
  if (w[0] === "wasm") {
    return buildRequest(shellRuntime, [":wasm", ...w.slice(1)], [], cwd, envMap, resolvedCmd);
  }
  if (w[0] === "javac" || w[0] === "javap" || w[0] === "jar" || w[0] === "javadoc") {
    return buildRequest(shellRuntime, w, bootClasspath, cwd, envMap, resolvedCmd);
  }
  if (w[0] === "java") {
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
        cp = rawCp.split(":").map((part) => bridge.resolvePath(cwd, part || "."));
      } else {
        break;
      }
    }
    if (w.length === 0) throw unavailableError("Missing Java entry");
    if (w[0] === ":js" || w[0] === ":python" || w[0] === ":wasm") {
      throw unavailableError(`Use the managed ${w[0].slice(1)} command`);
    }
    let argv;
    if (w[0] === "-version") {
      if (w.length !== 1) throw configError("-version does not accept extra arguments");
      argv = w;
      cp = [];
    } else if (w[0].startsWith("-") && w[0] !== "-jar") {
      throw configError(`Unsupported managed Java option: ${w[0]}`);
    } else {
      if (w[0].endsWith(".jar")) w = ["-jar", ...w];
      if (w[0] === "-jar") {
        if (w.length < 2) throw unavailableError("Missing JAR path");
        w[1] = bridge.resolvePath(cwd, w[1]);
        argv = w;
        cp = [];
      } else {
        argv = w;
      }
    }
    if (javaHome !== null) argv = [javaHome, ...argv];
    return buildRequest(shellRuntime, argv, cp, cwd, envMap, resolvedCmd);
  }
  throw unavailableError(`No managed command: ${first}`);
}

export class ShellError extends Error {
  constructor(message, { code, stageCodes, stdout, stderr, command }) {
    super(message);
    this.name = "ShellError";
    this.code = code;
    this.stageCodes = Object.freeze([...stageCodes]);
    this.stdout = stdout;
    this.stderr = stderr;
    this.command = command;
  }
}

async function executeAst(ast, config, stdoutOverride) {
  const items = ast.items;
  if (items.length > 1 && config.stdinBytes !== null) {
    throw configError("stdinText()/stdinBytes() is only supported on a single pipeline");
  }
  for (const item of items) {
    if (item.isAsync) {
      throw configError("Background operator (&) is not supported in tsh scripts");
    }
  }
  if (items.length === 0) {
    return Object.freeze({
      code: 0,
      stageCodes: Object.freeze([]),
      stdout: "",
      stderr: "",
      stdoutBytes: new Uint8Array(0),
      stderrBytes: new Uint8Array(0),
    });
  }

  const effectiveCwd = config.cwdOverride !== null
    ? String(bridge.resolveDirectory(config.baseCwd, config.cwdOverride))
    : config.baseCwd;
  const effStdout = stdoutOverride || config.stdoutMode;
  const effStderr = config.stderrMode;
  const envMap = config.env;
  let remainingBudget = Number(bridge.defaultMaxCaptureBytes());

  let lastCode = 0;
  let prevConnector = null;
  const allStageCodes = [];
  const stdoutChunks = [];
  const stdoutTexts = [];
  const stderrChunks = [];
  const stderrTexts = [];

  for (let idx = 0; idx < items.length; idx++) {
    const item = items[idx];
    if (prevConnector === "&&" && lastCode !== 0) {
      prevConnector = item.connector;
      continue;
    }
    if (prevConnector === "||" && lastCode === 0) {
      prevConnector = item.connector;
      continue;
    }

    const stages = item.stages || [item.command];
    const stageRequests = [];
    for (let s = 0; s < stages.length; s++) {
      stageRequests.push(resolveStageCommand(stages[s], s === stages.length - 1, effectiveCwd, envMap));
    }

    const stdinPayload =
      config.stdinBytes !== null ? Array.from(config.stdinBytes) : null;
    const handle = bridge.startPipeline({
      stages: stageRequests,
      stdinBytes: stdinPayload,
      stdoutMode: mapStreamMode(effStdout),
      stderrMode: mapStreamMode(effStderr),
      maxCaptureBytes: remainingBudget,
      foreground: false,
    });

    const res = await new Promise((resolve) => {
      handle.awaitCompletion((result) => resolve(result));
    });

    const outBytes = copyProxyBytes(res.stdout);
    const errBytes = copyProxyBytes(res.stderr);
    remainingBudget = Math.max(0, remainingBudget - outBytes.length - errBytes.length);

    // Pipeline-level errors (START_FAILED, RESOURCE_LIMIT, CLEANUP_FAILED, SOURCE_CLOSED)
    // and cancellations MUST immediately stop the compound list and reject (never swallowed).
    if (res.error !== null && res.error !== undefined) {
      const codeName = String(res.error);
      const detail = res.message ? String(res.message) : codeName;
      const err = new Error(`${codeName}: ${detail}`);
      err.code = codeName;
      throw err;
    }
    if (res.cancelled) {
      const err = new Error("CANCELLED: Pipeline cancelled");
      err.code = "CANCELLED";
      throw err;
    }

    lastCode = Number(res.exitCode ?? 0);
    const stageCodesLen = res.stageCodes ? Number(res.stageCodes.length) : 0;
    for (let s = 0; s < stageCodesLen; s++) {
      allStageCodes.push(Number(res.stageCodes[s]));
    }
    if (outBytes.length > 0) {
      stdoutChunks.push(outBytes);
      stdoutTexts.push(decodeUtf8(outBytes));
    }
    if (errBytes.length > 0) {
      stderrChunks.push(errBytes);
      // Decode each stage's stderr independently so partial bytes never merge across stages (M2-10).
      const lens = res.stderrLengths;
      const lensCount = lens ? Number(lens.length) : 0;
      let offset = 0;
      for (let s = 0; s < lensCount; s++) {
        const partLen = Number(lens[s]);
        if (partLen > 0) {
          stderrTexts.push(decodeUtf8(errBytes, offset, offset + partLen));
          offset += partLen;
        }
      }
      if (offset < errBytes.length) {
        stderrTexts.push(decodeUtf8(errBytes, offset, errBytes.length));
      }
    }

    prevConnector = item.connector;
  }

  const finalStdoutBytes = concatUint8Arrays(stdoutChunks);
  const finalStderrBytes = concatUint8Arrays(stderrChunks);
  const finalStdout = stdoutTexts.join("");
  const finalStderr = stderrTexts.join("");
  const result = Object.freeze({
    code: lastCode,
    stageCodes: Object.freeze(allStageCodes),
    stdout: finalStdout,
    stderr: finalStderr,
    stdoutBytes: finalStdoutBytes,
    stderrBytes: finalStderrBytes,
  });

  if (lastCode !== 0 && !config.noThrow) {
    throw new ShellError(`Command exited with code ${lastCode}: ${config.commandDisplay}`, {
      code: lastCode,
      stageCodes: allStageCodes,
      stdout: finalStdout,
      stderr: finalStderr,
      command: config.commandDisplay,
    });
  }
  return result;
}

export class CommandBuilder {
  constructor(ast, config) {
    this._ast = ast;
    this._config = Object.freeze(config);
    Object.freeze(this);
  }

  _with(patch) {
    return new CommandBuilder(this._ast, { ...this._config, ...patch });
  }

  cwd(dir) {
    if (typeof dir !== "string") {
      throw new TypeError("cwd() requires a string directory");
    }
    return this._with({ cwdOverride: dir });
  }

  env(keyOrMap, maybeVal) {
    const nextEnv = { ...this._config.env };
    if (typeof keyOrMap === "string") {
      if (arguments.length < 2) {
        throw new TypeError("env(key, value) requires a value");
      }
      nextEnv[keyOrMap] = String(maybeVal);
    } else if (keyOrMap && typeof keyOrMap === "object" && !Array.isArray(keyOrMap)) {
      for (const k of Object.keys(keyOrMap)) {
        nextEnv[k] = String(keyOrMap[k]);
      }
    } else {
      throw new TypeError("env() expects (key, value) or a plain object");
    }
    return this._with({ env: Object.freeze(nextEnv) });
  }

  stdinText(text) {
    if (typeof text !== "string") {
      throw new TypeError("stdinText() requires a string");
    }
    return this._with({ stdinBytes: encodeUtf8(text) });
  }

  stdinBytes(bytes) {
    if (bytes instanceof Uint8Array) {
      return this._with({ stdinBytes: new Uint8Array(bytes) });
    }
    if (Array.isArray(bytes)) {
      return this._with({ stdinBytes: Uint8Array.from(bytes) });
    }
    throw new TypeError("stdinBytes() requires a Uint8Array");
  }

  quiet(on = true) {
    const mode = on ? "null" : "inherit";
    return this._with({ stdoutMode: mode, stderrMode: mode });
  }

  noThrow(on = true) {
    return this._with({ noThrow: Boolean(on) });
  }

  stdout(mode) {
    return this._with({ stdoutMode: validateStreamMode(mode) });
  }

  stderr(mode) {
    return this._with({ stderrMode: validateStreamMode(mode) });
  }

  _start(stdoutOverride) {
    return executeAst(this._ast, this._config, stdoutOverride);
  }

  then(onFulfilled, onRejected) {
    return this._start(null).then(onFulfilled, onRejected);
  }

  catch(onRejected) {
    return this._start(null).catch(onRejected);
  }

  finally(onFinally) {
    return this._start(null).finally(onFinally);
  }

  text() {
    return this._start("piped").then((res) => stripOneTrailingNewline(res.stdout));
  }

  lines() {
    return this._start("piped").then((res) => splitLines(res.stdout));
  }

  json() {
    return this._start("piped").then((res) => JSON.parse(res.stdout));
  }

  bytes() {
    return this._start("piped").then((res) => res.stdoutBytes);
  }
}

function getRawText(val) {
  if (val && typeof val === "object" && Object.prototype.hasOwnProperty.call(val, RAW_SYMBOL)) {
    return val[RAW_SYMBOL];
  }
  return null;
}

export function $(strings, ...values) {
  const ast = parseTemplate(strings, values, getRawText);
  const commandDisplay = strings.join("${...}").trim();
  return new CommandBuilder(ast, {
    baseCwd: scriptCwd,
    cwdOverride: null,
    env: Object.freeze({ ...scriptEnv }),
    stdinBytes: null,
    stdoutMode: "inherit",
    stderrMode: "inherit",
    noThrow: false,
    commandDisplay,
  });
}

Object.defineProperties($, {
  args: { value: scriptArgs, enumerable: true, writable: false, configurable: false },
  scriptPath: { value: scriptPathValue, enumerable: true, writable: false, configurable: false },
  env: {
    get() {
      return Object.freeze({ ...scriptEnv });
    },
    enumerable: true,
    configurable: false,
  },
  cwd: {
    value() {
      return scriptCwd;
    },
    enumerable: true,
    writable: false,
    configurable: false,
  },
  cd: {
    value(dir) {
      if (typeof dir !== "string") {
        throw new TypeError("$.cd() requires a directory string");
      }
      scriptCwd = String(bridge.resolveDirectory(scriptCwd, dir));
    },
    enumerable: true,
    writable: false,
    configurable: false,
  },
  setEnv: {
    value(key, val) {
      if (typeof key !== "string" || key.length === 0) {
        throw new TypeError("$.setEnv() requires a non-empty key string");
      }
      scriptEnv[key] = String(val);
    },
    enumerable: true,
    writable: false,
    configurable: false,
  },
  raw: {
    value(text) {
      if (typeof text !== "string") {
        throw new TypeError("$.raw() requires a string");
      }
      return Object.freeze({ [RAW_SYMBOL]: text });
    },
    enumerable: true,
    writable: false,
    configurable: false,
  },
});

/** Internal entry for `tsh -c "<cmd>"` (not re-exported by public "tsh" module). */
export async function __runCommandLine(cmdText) {
  const ast = parseLine(String(cmdText));
  const res = await executeAst(
    ast,
    {
      baseCwd: scriptCwd,
      cwdOverride: null,
      env: Object.freeze({ ...scriptEnv }),
      stdinBytes: null,
      stdoutMode: "inherit",
      stderrMode: "inherit",
      noThrow: true,
      commandDisplay: String(cmdText),
    },
    null
  );
  return res.code;
}
