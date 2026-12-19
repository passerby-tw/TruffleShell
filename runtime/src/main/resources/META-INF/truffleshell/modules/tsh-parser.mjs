/**
 * Pluggable TruffleShell parser module (tsh:parser).
 *
 * Uses the compiled upstream deno_task_shell.wasm parser inside tsh's controlled
 * js + wasm polyglot Context when GraalWasm is installed, and falls back to the
 * built-in JS parser when running bare truffleshell.jar without GraalWasm.
 *
 * All execution still routes 100% through JVK (sys.spawn / builtins); deno_task_shell
 * is used strictly as a pure syntax parser producing SequentialList ASTs.
 */

import { __get } from "jvk:_bootstrap";

const wasmParser = __get("parser");
const useWasm = Boolean(wasmParser && wasmParser.available);

export const parserBackend = useWasm
  ? `deno_task_shell-wasm (${wasmParser.version()})`
  : "js-fallback";

function configError(message) {
  const err = new Error(`CONFIG_ERROR: ${message}`);
  err.truffleShellError = true;
  return err;
}

function appendText(parts, text) {
  if (!text) return;
  const last = parts.length > 0 ? parts[parts.length - 1] : null;
  if (last && last.kind === "Text") {
    last.value += text;
  } else {
    parts.push({ kind: "Text", value: text });
  }
}

export function expandWord(parts, lookup) {
  let out = "";
  for (const part of parts) {
    if (part.kind === "Variable") {
      out += lookup(part.name);
    } else if (part.kind === "Quoted") {
      out += expandWord(part.parts, lookup);
    } else {
      out += part.value;
    }
  }
  return out;
}

// --- deno_task_shell.wasm AST adapter ---

function convertWordParts(denoParts, out) {
  for (const part of denoParts) {
    if (part.kind === "text") {
      appendText(out, part.value);
    } else if (part.kind === "variable") {
      out.push({ kind: "Variable", name: part.value });
    } else if (part.kind === "tilde") {
      out.push({ kind: "Variable", name: "HOME" });
    } else if (part.kind === "quoted") {
      const inner = [];
      convertWordParts(part.value, inner);
      out.push({ kind: "Quoted", parts: inner });
    } else if (part.kind === "command") {
      throw configError("Command substitution $(...) is not supported in Phase 1");
    } else {
      throw configError(`Unsupported shell word syntax: ${part.kind}`);
    }
  }
}

function convertWord(denoParts) {
  const out = [];
  convertWordParts(denoParts, out);
  return out;
}

function convertRedirect(redirect) {
  if (!redirect) return { stdout: null, stderr: null };
  const op = redirect.op;
  if (!op) throw configError("Missing redirection operator");
  if (op.kind === "input") {
    throw configError("Input redirection (<) is not supported in Phase 1");
  }
  if (op.kind !== "output") {
    throw configError(`Unsupported redirection operator: ${op.kind}`);
  }
  const append = op.value === "append";
  const ioFile = redirect.ioFile;
  if (!ioFile) throw configError("Missing redirection target");
  if (ioFile.kind === "fd") {
    throw configError(`File descriptor duplication (>&${ioFile.value}) is not supported in Phase 1`);
  }
  if (ioFile.kind !== "word") {
    throw configError(`Unsupported redirection target: ${ioFile.kind}`);
  }
  const pathParts = convertWord(ioFile.value);
  const maybeFd = redirect.maybeFd;
  if (maybeFd === null || maybeFd === undefined) {
    return { stdout: { pathParts, append }, stderr: null };
  }
  if (maybeFd.kind === "fd" && maybeFd.fd === 1) {
    return { stdout: { pathParts, append }, stderr: null };
  }
  if (maybeFd.kind === "fd" && maybeFd.fd === 2) {
    return { stdout: null, stderr: { pathParts, append } };
  }
  if (maybeFd.kind === "stdoutStderr") {
    throw configError("Combined stdout/stderr redirection (&>, &>>) is not yet supported in Phase 1");
  }
  throw configError("Unsupported redirection file descriptor");
}

function convertCommandNode(cmdNode) {
  const cmdInner = cmdNode.inner;
  if (!cmdInner) throw configError("Empty command");
  if (cmdInner.kind === "subshell") {
    throw configError("Subshells (...) are not supported in Phase 1");
  }
  if (cmdInner.kind !== "simple") {
    throw configError(`Unsupported command node: ${cmdInner.kind}`);
  }
  if (cmdInner.envVars && cmdInner.envVars.length > 0) {
    throw configError(
      "Per-command environment prefixes (KEY=VAL cmd) are not supported in Phase 1; use set/export"
    );
  }
  const wordParts = cmdInner.args.map(convertWord);
  const { stdout, stderr } = convertRedirect(cmdNode.redirect);
  return {
    wordParts,
    stdout,
    stderr,
    redirected: stdout !== null || stderr !== null,
  };
}

function collectPipeStages(inner, outStages) {
  if (!inner) throw configError("Empty pipeline");
  if (inner.kind === "command") {
    outStages.push(convertCommandNode(inner));
    return;
  }
  if (inner.kind === "pipeSequence") {
    if (inner.op === "stdoutStderr") {
      throw configError("Combined pipe (|&) is not supported in M1");
    }
    if (inner.op !== "stdout") {
      throw configError(`Unsupported pipe operator: ${inner.op}`);
    }
    outStages.push(convertCommandNode(inner.current));
    collectPipeStages(inner.next, outStages);
    return;
  }
  throw configError(`Unsupported pipeline node: ${inner.kind}`);
}

function convertLeafSequence(seq, isAsync, connector) {
  if (seq.kind === "shellVar") {
    if (isAsync) {
      throw configError("Variable assignment cannot run in background");
    }
    const assignParts = [{ kind: "Text", value: `${seq.name}=` }];
    convertWordParts(seq.value, assignParts);
    const cmd = {
      wordParts: [[{ kind: "Text", value: "set" }], assignParts],
      stdout: null,
      stderr: null,
      redirected: false,
    };
    return {
      stages: [cmd],
      command: cmd,
      isAsync: false,
      connector,
    };
  }
  if (seq.kind !== "pipeline") {
    throw configError(`Unsupported shell sequence node: ${seq.kind}`);
  }
  if (seq.negated) {
    throw configError("Pipeline negation (!) is not supported in Phase 1");
  }
  const stages = [];
  collectPipeStages(seq.inner, stages);
  if (stages.length === 0) throw configError("Empty pipeline");
  if (isAsync && stages.length > 1) {
    throw configError("Background pipelines (&) are not supported in M1");
  }
  if (stages.length > 1) {
    for (let i = 0; i < stages.length - 1; i++) {
      if (stages[i].redirected) {
        throw configError("Only the last pipeline stage may redirect output");
      }
    }
  }
  return {
    stages,
    command: stages[0],
    isAsync,
    connector,
  };
}

function flattenBooleanList(seq, entries) {
  if (seq.kind === "booleanList") {
    flattenBooleanList(seq.current, entries);
    const op = seq.op === "and" ? "&&" : "||";
    entries[entries.length - 1].connector = op;
    flattenBooleanList(seq.next, entries);
  } else {
    entries.push({ seq, connector: null });
  }
}

function parseLineWasm(line) {
  const raw = wasmParser.parseJson(line);
  const response = JSON.parse(raw);
  if (response.err !== undefined) {
    const message = String(response.err).trim();
    if (message === "Empty command.") {
      return { items: [] };
    }
    throw configError(message);
  }
  const list = response.ok;
  if (!list || !Array.isArray(list.items)) {
    throw configError("Invalid AST from deno_task_shell parser");
  }
  const items = [];
  for (let i = 0; i < list.items.length; i++) {
    const item = list.items[i];
    const hasNext = i + 1 < list.items.length;
    const isAsync = Boolean(item.isAsync);
    const seq = item.sequence;
    if (seq.kind === "booleanList") {
      if (isAsync) {
        throw configError("Background boolean lists (&& / || with &) are not supported in Phase 1");
      }
      const entries = [];
      flattenBooleanList(seq, entries);
      entries[entries.length - 1].connector = hasNext ? ";" : null;
      for (const entry of entries) {
        items.push(convertLeafSequence(entry.seq, false, entry.connector));
      }
    } else {
      const connector = isAsync ? "&" : hasNext ? ";" : null;
      items.push(convertLeafSequence(seq, isAsync, connector));
    }
  }
  return { items };
}

// --- Built-in JS fallback parser (used when GraalWasm is not installed) ---

function rawVarStart(ch) {
  return /[A-Za-z_]/.test(ch);
}

function scanVar(line, dollarIndex) {
  if (line[dollarIndex + 1] === "{") {
    const close = line.indexOf("}", dollarIndex + 2);
    if (close < 0) throw configError("Unterminated variable expansion");
    const name = line.slice(dollarIndex + 2, close);
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(name)) {
      throw configError(`Invalid variable expansion: \${${name}}`);
    }
    return { name, end: close + 1 };
  }
  let j = dollarIndex + 1;
  while (j < line.length && /[A-Za-z0-9_]/.test(line[j])) j++;
  return { name: line.slice(dollarIndex + 1, j), end: j };
}

function tokenizeFallback(line) {
  const tokens = [];
  let parts = [];
  let quotedParts = null;
  let inToken = false;
  let quote = null;

  function flushWord() {
    if (!inToken) return;
    tokens.push({ kind: "word", parts });
    parts = [];
    inToken = false;
  }

  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (quote === "'") {
      if (ch === "'") {
        parts.push({ kind: "Quoted", parts: quotedParts });
        quotedParts = null;
        quote = null;
      } else {
        appendText(quotedParts, ch);
      }
      continue;
    }
    if (quote === '"') {
      if (ch === '"') {
        parts.push({ kind: "Quoted", parts: quotedParts });
        quotedParts = null;
        quote = null;
      } else if (ch === "\\") {
        if (i + 1 >= line.length) throw configError("Unterminated quote or escape");
        const next = line[++i];
        if (next === '"' || next === "\\" || next === "$" || next === "`") {
          appendText(quotedParts, next);
        } else {
          appendText(quotedParts, "\\" + next);
        }
      } else if (
        ch === "$" &&
        i + 1 < line.length &&
        (rawVarStart(line[i + 1]) || line[i + 1] === "{")
      ) {
        const v = scanVar(line, i);
        quotedParts.push({ kind: "Variable", name: v.name });
        i = v.end - 1;
      } else {
        appendText(quotedParts, ch);
      }
      continue;
    }
    if (ch === " " || ch === "\t" || ch === "\r") {
      flushWord();
      continue;
    }
    if (ch === "\n") {
      flushWord();
      const prev = tokens.length > 0 ? tokens[tokens.length - 1] : null;
      if (
        prev &&
        !(
          prev.kind === "op" &&
          (prev.op === ";" || prev.op === "&&" || prev.op === "||" || prev.op === "|" || prev.op === "&")
        )
      ) {
        tokens.push({ kind: "op", op: ";" });
      }
      continue;
    }
    if (ch === "#" && !inToken) {
      while (i < line.length && line[i] !== "\n") i++;
      if (i < line.length && line[i] === "\n") i--;
      continue;
    }
    if (ch === "'") {
      quote = "'";
      quotedParts = [];
      inToken = true;
      continue;
    }
    if (ch === '"') {
      quote = '"';
      quotedParts = [];
      inToken = true;
      continue;
    }
    if (ch === "\\") {
      if (i + 1 >= line.length) throw configError("Unterminated quote or escape");
      if (line[i + 1] === "\n") {
        i++;
        continue;
      }
      appendText(parts, line[++i]);
      inToken = true;
      continue;
    }
    if (ch === ";" || ch === "&") {
      flushWord();
      if (ch === "&" && line[i + 1] === "&") {
        i++;
        tokens.push({ kind: "op", op: "&&" });
      } else {
        tokens.push({ kind: "op", op: ch });
      }
      continue;
    }
    if (ch === "|") {
      flushWord();
      if (line[i + 1] === "|") {
        i++;
        tokens.push({ kind: "op", op: "||" });
      } else if (line[i + 1] === "&") {
        i++;
        tokens.push({ kind: "op", op: "|&" });
      } else {
        tokens.push({ kind: "op", op: "|" });
      }
      continue;
    }
    if ((ch === ">" || ((ch === "1" || ch === "2") && line[i + 1] === ">")) && !inToken) {
      let op = ch === "1" || ch === "2" ? (i++, ch + ">") : ">";
      if (line[i + 1] === ">") {
        op += ">";
        i++;
      }
      tokens.push({ kind: "op", op });
      continue;
    }
    if (
      ch === "$" &&
      i + 1 < line.length &&
      (rawVarStart(line[i + 1]) || line[i + 1] === "{")
    ) {
      const v = scanVar(line, i);
      parts.push({ kind: "Variable", name: v.name });
      inToken = true;
      i = v.end - 1;
      continue;
    }
    appendText(parts, ch);
    inToken = true;
  }
  if (quote !== null) throw configError("Unterminated quote or escape");
  flushWord();
  return tokens;
}

function parseLineFallback(line) {
  const tokens = tokenizeFallback(line);
  const items = [];
  let currentStages = [];
  let wordParts = [];
  let stdout = null;
  let stderr = null;

  function buildStage() {
    const stage = {
      wordParts,
      stdout,
      stderr,
      redirected: stdout !== null || stderr !== null,
    };
    wordParts = [];
    stdout = null;
    stderr = null;
    return stage;
  }

  function flush(isAsync, connector) {
    if (wordParts.length === 0) {
      if (stdout !== null || stderr !== null) {
        throw configError("Redirection requires a command");
      }
      if (currentStages.length > 0) {
        throw configError("Unexpected trailing pipe |");
      }
      if (isAsync || connector === "&&" || connector === "||") {
        throw configError(`Unexpected operator ${isAsync ? "&" : connector}`);
      }
      if (items.length > 0) {
        const prevConn = items[items.length - 1].connector;
        if (prevConn === "&&" || prevConn === "||") {
          throw configError(`Unexpected trailing operator ${prevConn}`);
        }
      }
      return;
    }
    currentStages.push(buildStage());
    if (isAsync && currentStages.length > 1) {
      throw configError("Background pipelines (&) are not supported in M1");
    }
    if (currentStages.length > 1) {
      for (let k = 0; k < currentStages.length - 1; k++) {
        if (currentStages[k].redirected) {
          throw configError("Only the last pipeline stage may redirect output");
        }
      }
    }
    items.push({
      stages: currentStages,
      command: currentStages[0],
      isAsync,
      connector,
    });
    currentStages = [];
  }

  for (let i = 0; i < tokens.length; i++) {
    const tok = tokens[i];
    if (tok.kind === "op") {
      if (tok.op === "|&") {
        throw configError("Combined pipe (|&) is not supported in M1");
      }
      if (tok.op === "|") {
        if (wordParts.length === 0) {
          throw configError("Unexpected operator |");
        }
        currentStages.push(buildStage());
        continue;
      }
      if (tok.op === ";" || tok.op === "&&" || tok.op === "||") {
        flush(false, tok.op);
        continue;
      }
      if (tok.op === "&") {
        flush(true, "&");
        continue;
      }
      if (
        tok.op === ">" ||
        tok.op === ">>" ||
        tok.op === "1>" ||
        tok.op === "1>>" ||
        tok.op === "2>" ||
        tok.op === "2>>"
      ) {
        if (i + 1 >= tokens.length || tokens[i + 1].kind !== "word") {
          throw configError(`Missing redirection path after ${tok.op}`);
        }
        const pathParts = tokens[++i].parts;
        const append = tok.op.endsWith(">>");
        if (tok.op.startsWith("2")) {
          if (stderr !== null) throw configError("Duplicate stderr redirection");
          stderr = { pathParts, append };
        } else {
          if (stdout !== null) throw configError("Duplicate stdout redirection");
          stdout = { pathParts, append };
        }
        continue;
      }
    }
    wordParts.push(tok.parts);
  }
  flush(false, null);
  return { items };
}

/**
 * Parse a shell line into a SequentialList AST:
 *   { items: [ { stages, command: { wordParts, stdout, stderr, redirected }, isAsync, connector } ] }
 */
export function parseLine(line) {
  return useWasm ? parseLineWasm(line) : parseLineFallback(line);
}

let templateNonceCounter = 0;

function pickSlotPrefix(staticChunks) {
  const combined = staticChunks.join("\n");
  while (true) {
    templateNonceCounter += 1;
    const candidate = `__TSHSLOT${templateNonceCounter}X`;
    if (!combined.includes(candidate)) {
      return candidate;
    }
  }
}

/**
 * Parse a tagged template (strings + interpolated values) using AST-slot substitution
 * (v0.2 §3.2.1, M2-SPEC §2, D5/D6 Scheme A). Both deno_task_shell.wasm and js-fallback
 * preserve Quoted boundaries and validate slot positions, count, and order before launch.
 */
export function parseTemplate(strings, values, getRawText) {
  if (!Array.isArray(strings) || strings.length === 0) {
    throw new TypeError("Template strings array is required");
  }
  const slots = [];
  const staticPieces = [];
  for (let i = 0; i < strings.length; i++) {
    staticPieces.push(String(strings[i]));
    if (i < values.length) {
      const val = values[i];
      const rawText = getRawText ? getRawText(val) : null;
      if (rawText !== null) {
        staticPieces.push(rawText);
      } else if (val === null || val === undefined) {
        throw new TypeError("Template interpolation cannot be null or undefined");
      } else if (typeof val === "string" || typeof val === "number" || typeof val === "boolean") {
        slots.push({ kind: "scalar", text: String(val) });
      } else if (Array.isArray(val)) {
        const items = new Array(val.length);
        for (let k = 0; k < val.length; k++) {
          if (!(k in val) || typeof val[k] !== "string") {
            throw new TypeError("Array template interpolation must contain only strings (no holes)");
          }
          items[k] = val[k];
        }
        slots.push({ kind: "array", items });
      } else {
        throw new TypeError(`Unsupported template interpolation type: ${typeof val}`);
      }
    }
  }

  const prefix = pickSlotPrefix(staticPieces);
  let source = "";
  let slotIdx = 0;
  for (let i = 0; i < strings.length; i++) {
    source += String(strings[i]);
    if (i < values.length) {
      const rawText = getRawText ? getRawText(values[i]) : null;
      if (rawText !== null) {
        source += rawText;
      } else {
        source += `${prefix}_${slotIdx}__`;
        slotIdx += 1;
      }
    }
  }

  const ast = parseLine(source);
  if (slots.length === 0) {
    return ast;
  }

  const slotRe = new RegExp(`${prefix}_(\\d+)__`, "g");
  const seenSlots = [];

  function resolvePartList(parts, insideQuoted, position) {
    const out = [];
    for (const part of parts) {
      if (part.kind === "Variable") {
        if (part.name.includes(prefix)) {
          throw configError("Ambiguous template interpolation inside variable expansion");
        }
        out.push(part);
      } else if (part.kind === "Quoted") {
        out.push({ kind: "Quoted", parts: resolvePartList(part.parts, true, position) });
      } else {
        const text = part.value;
        slotRe.lastIndex = 0;
        let lastEnd = 0;
        let match;
        while ((match = slotRe.exec(text)) !== null) {
          if (match.index > lastEnd) {
            out.push({ kind: "Text", value: text.slice(lastEnd, match.index) });
          }
          const id = Number(match[1]);
          if (!Number.isInteger(id) || id < 0 || id >= slots.length) {
            throw configError("Invalid template interpolation slot reference");
          }
          const slot = slots[id];
          seenSlots.push(id);
          if (slot.kind === "array") {
            throw new TypeError(
              insideQuoted
                ? "Array interpolation is not allowed inside quotes"
                : position === "command"
                  ? "Array interpolation is not allowed in command position"
                  : position === "redirect"
                    ? "Array interpolation is not allowed as a redirection target"
                    : "Array interpolation must occupy a standalone unquoted argument"
            );
          }
          out.push({ kind: "Literal", value: slot.text });
          lastEnd = slotRe.lastIndex;
        }
        if (lastEnd < text.length) {
          out.push({ kind: "Text", value: text.slice(lastEnd) });
        }
      }
    }
    return out;
  }

  function resolveWord(parts, position) {
    // Check for standalone unquoted array slot BEFORE recursive part walk
    if (parts.length === 1 && parts[0].kind === "Text") {
      const text = parts[0].value;
      slotRe.lastIndex = 0;
      const m = slotRe.exec(text);
      if (m && m.index === 0 && slotRe.lastIndex === text.length) {
        const id = Number(m[1]);
        if (!Number.isInteger(id) || id < 0 || id >= slots.length) {
          throw configError("Invalid template interpolation slot reference");
        }
        const slot = slots[id];
        seenSlots.push(id);
        if (slot.kind === "array") {
          if (position !== "arg") {
            throw new TypeError(
              position === "command"
                ? "Array interpolation is not allowed in command position"
                : "Array interpolation is not allowed as a redirection target"
            );
          }
          return slot.items.map((item) => [{ kind: "Literal", value: item }]);
        }
        return [[{ kind: "Literal", value: slot.text }]];
      }
    }
    return [resolvePartList(parts, false, position)];
  }

  function resolveStage(stage) {
    const resolvedWords = [];
    for (let w = 0; w < stage.wordParts.length; w++) {
      const pos = w === 0 ? "command" : "arg";
      const expandedWords = resolveWord(stage.wordParts[w], pos);
      for (const word of expandedWords) {
        resolvedWords.push(word);
      }
    }
    let stdout = stage.stdout;
    if (stdout) {
      const res = resolveWord(stdout.pathParts, "redirect");
      stdout = { pathParts: res[0], append: stdout.append };
    }
    let stderr = stage.stderr;
    if (stderr) {
      const res = resolveWord(stderr.pathParts, "redirect");
      stderr = { pathParts: res[0], append: stderr.append };
    }
    return {
      wordParts: resolvedWords,
      stdout,
      stderr,
      redirected: stdout !== null || stderr !== null,
    };
  }

  const resolvedItems = ast.items.map((item) => {
    const stages = (item.stages || [item.command]).map(resolveStage);
    return {
      stages,
      command: stages[0],
      isAsync: item.isAsync,
      connector: item.connector,
    };
  });

  if (seenSlots.length !== slots.length) {
    throw configError("Ambiguous or dropped template interpolation slot");
  }
  for (let i = 0; i < slots.length; i++) {
    if (seenSlots[i] !== i) {
      throw configError("Template interpolation slot order mismatch");
    }
  }
  return { items: resolvedItems };
}
