import { __get } from "jvk:_bootstrap";
import { EventEmitter } from "node:events";

const core = __get("process");

class StdinStream extends EventEmitter {
  constructor() {
    super();
    this._flowing = false;
  }

  resume() {
    if (!this._flowing) {
      this._flowing = true;
      core.startStdin(
        (chunk) => this.emit("data", chunk),
        () => {
          this._flowing = false;
          this.emit("end");
        }
      );
    }
    return this;
  }

  pause() {
    if (this._flowing) {
      this._flowing = false;
      core.pauseStdin();
    }
    return this;
  }

  on(event, listener) {
    super.on(event, listener);
    if (event === "data") this.resume();
    return this;
  }
}

export const argv = Array.from(core.argv());
export const env = Object.freeze({ ...core.env() });
export const stdin = new StdinStream();
export const stdout = Object.freeze({
  write(chunk) {
    return core.writeOut(String(chunk));
  },
});
export const stderr = Object.freeze({
  write(chunk) {
    return core.writeErr(String(chunk));
  },
});

export function cwd() {
  return String(core.cwd());
}

export function exit(code = 0) {
  stdin.pause();
  core.exit(Number(code) || 0);
}

const processObj = Object.freeze({
  argv,
  env,
  stdin,
  stdout,
  stderr,
  cwd,
  exit,
});

export default processObj;
