import process from "node:process";
import * as tbox from "jvk:tbox";
import { runPs } from "tbox:ps";
import { runTop } from "tbox:top";
import { runShutdown } from "tbox:shutdown";

const applet = tbox.appletName();
const args = tbox.appletArgs();

switch (applet) {
  case "ps":
    runPs(args);
    break;
  case "top":
    runTop(args);
    break;
  case "shutdown":
    runShutdown(args);
    break;
  default:
    process.stderr.write(`ENTRY_NOT_FOUND: Unknown TBox applet: ${applet}\n`);
    process.exit(127);
    break;
}
