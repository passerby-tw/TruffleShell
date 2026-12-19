import process from "node:process";

export function runPwd() {
  process.stdout.write(process.cwd() + "\n");
}
