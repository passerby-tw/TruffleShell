import process from "node:process";

export function runEcho(args) {
  process.stdout.write(args.join(" ") + "\n");
}
