import process from "node:process";
import * as tbox from "jvk:tbox";

export function runShutdown(args) {
  if (args.length > 0) {
    process.stderr.write("shutdown: unsupported arguments; usage: shutdown\n");
    process.exit(2);
    return;
  }
  tbox.requestShutdown();
  process.exit(0);
}
