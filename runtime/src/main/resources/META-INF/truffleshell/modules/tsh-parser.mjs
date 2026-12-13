/**
 * Pluggable TruffleShell parser module (tsh:parser).
 * Produces a deno_task_shell-shaped SequentialList AST with structured WordPart nodes
 * so variable expansion runs at command evaluation time and Phase 1B can swap in
 * compiled deno_task_shell WASM without altering tsh.js execution.
 */

export const parserBackend = "js-fallback";

function configError(message) {
  const err = new Error(`CONFIG_ERROR: ${message}`);
  err.truffleShellError = true;
  return err;
}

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

function appendText(parts, text) {
  if (!text) return;
  const last = parts.length > 0 ? parts[parts.length - 1] : null;
  if (last && last.kind === "Text") {
    last.value += text;
  } else {
    parts.push({ kind: "Text", value: text });
  }
}

function tokenize(line) {
  const tokens = [];
  let parts = [];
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
        quote = null;
      } else {
        appendText(parts, ch);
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
          appendText(parts, next);
        } else {
          appendText(parts, "\\" + next);
        }
      } else if (
        ch === "$" &&
        i + 1 < line.length &&
        (rawVarStart(line[i + 1]) || line[i + 1] === "{")
      ) {
        const v = scanVar(line, i);
        parts.push({ kind: "Variable", name: v.name });
        i = v.end - 1;
      } else {
        appendText(parts, ch);
      }
      continue;
    }
    if (ch === " " || ch === "\t") {
      flushWord();
      continue;
    }
    if (ch === "#" && !inToken) {
      break;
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
      } else {
        tokens.push({ kind: "op", op: "|" });
      }
      continue;
    }
    if ((ch === ">" || (ch === "2" && line[i + 1] === ">")) && !inToken) {
      let op = ch === "2" ? (i++, "2>") : ">";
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

export function expandWord(parts, lookup) {
  let out = "";
  for (const part of parts) {
    if (part.kind === "Variable") {
      out += lookup(part.name);
    } else {
      out += part.value;
    }
  }
  return out;
}

/**
 * Parse a shell line into a deno_task_shell-aligned SequentialList AST:
 *   { items: [ { command: { wordParts, stdout, stderr, redirected }, isAsync, connector } ] }
 */
export function parseLine(line) {
  const tokens = tokenize(line);
  const items = [];
  let wordParts = [];
  let stdout = null;
  let stderr = null;

  function flush(isAsync, connector) {
    if (wordParts.length === 0) {
      if (stdout !== null || stderr !== null) {
        throw configError("Redirection requires a command");
      }
      if (isAsync || connector === "&&" || connector === "||") {
        throw configError(`Unexpected operator ${isAsync ? "&" : connector}`);
      }
      return;
    }
    items.push({
      command: {
        wordParts,
        stdout,
        stderr,
        redirected: stdout !== null || stderr !== null,
      },
      isAsync,
      connector,
    });
    wordParts = [];
    stdout = null;
    stderr = null;
  }

  for (let i = 0; i < tokens.length; i++) {
    const tok = tokens[i];
    if (tok.kind === "op") {
      if (tok.op === "|") {
        throw configError("Pipelines (|) are not yet enabled in Phase 1A");
      }
      if (tok.op === ";" || tok.op === "&&" || tok.op === "||") {
        flush(false, tok.op);
        continue;
      }
      if (tok.op === "&") {
        flush(true, "&");
        continue;
      }
      if (tok.op === ">" || tok.op === ">>" || tok.op === "2>" || tok.op === "2>>") {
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
