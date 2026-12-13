import process from "node:process";
import * as tbox from "jvk:tbox";

const TERMINAL_STATES = new Set(["EXITED", "FAILED", "CANCELLED"]);

export function formatProcessTable(rows) {
  const active = rows.filter((row) => !TERMINAL_STATES.has(row.state));
  let out = "PID\tPPID\tVT\tSTATE\tRUNTIME\tCOMMAND\n";
  for (const row of active) {
    const vt = Number(row.terminalId) >= 0 ? String(row.terminalId) : "-";
    out += `${row.pid}\t${row.parentPid}\t${vt}\t${row.state}\t${row.runtimeId}\t${row.command}\n`;
  }
  return { text: out, activeCount: active.length };
}

export function runPs(args) {
  if (args.length > 0) {
    process.stderr.write("ps: unsupported arguments; usage: ps\n");
    process.exit(2);
    return;
  }
  const rows = Array.from(tbox.processList());
  const { text } = formatProcessTable(rows);
  process.stdout.write(text);
  process.exit(0);
}
