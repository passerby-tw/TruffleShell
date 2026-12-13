import process from "node:process";
import { setInterval, clearInterval } from "node:timers";
import * as tbox from "jvk:tbox";
import { formatProcessTable } from "tbox:ps";

function renderSnapshot(interactive) {
  const rows = Array.from(tbox.processList());
  const { text, activeCount } = formatProcessTable(rows);
  const prefix = interactive ? "\x1b[H\x1b[2J" : "";
  const header = `TBox top - ${activeCount} active JVP(s)${interactive ? "  (press q + Enter or Ctrl-C to quit)" : ""}\n`;
  process.stdout.write(prefix + header + text);
}

export function runTop(args) {
  const batch =
    args.length === 3 && args[0] === "-b" && args[1] === "-n" && args[2] === "1";
  if (args.length > 0 && !batch) {
    process.stderr.write("top: unsupported arguments; usage: top [-b -n 1]\n");
    process.exit(2);
    return;
  }
  if (batch) {
    renderSnapshot(false);
    process.exit(0);
    return;
  }

  renderSnapshot(true);
  let closed = false;
  let lineBuf = "";
  const timerId = setInterval(() => {
    if (closed) return;
    try {
      renderSnapshot(true);
    } catch (failure) {
      closed = true;
      clearInterval(timerId);
      process.stdin.pause();
      process.stderr.write(`top: ${failure && failure.message ? failure.message : failure}\n`);
      process.exit(1);
    }
  }, 1000);

  function stopCleanly() {
    if (closed) return;
    closed = true;
    clearInterval(timerId);
    process.stdin.pause();
    process.exit(0);
  }

  process.stdin.on("data", (chunk) => {
    if (closed) return;
    const text = String(chunk);
    for (let i = 0; i < text.length; i++) {
      const ch = text[i];
      if (ch === "\r" || ch === "\n") {
        if (lineBuf.trim().toLowerCase() === "q") {
          stopCleanly();
          return;
        }
        lineBuf = "";
      } else if (ch === "q" || ch === "Q") {
        // Also support immediate single-key 'q' when frontend delivers unbuffered bytes.
        lineBuf += ch;
        if (lineBuf.trim().toLowerCase() === "q" && i === text.length - 1) {
          stopCleanly();
          return;
        }
      } else {
        lineBuf += ch;
      }
    }
  });

  process.stdin.on("end", () => {
    stopCleanly();
  });
}
