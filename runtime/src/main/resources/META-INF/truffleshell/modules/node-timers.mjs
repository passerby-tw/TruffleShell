import { __get } from "jvk:_bootstrap";

const core = __get("timers");

export function setTimeout(callback, delay = 0, ...args) {
  if (typeof callback !== "function") {
    throw new TypeError("Callback must be a function");
  }
  const ms = Math.max(0, Number(delay) || 0);
  return core.scheduleTimer(ms, false, () => callback(...args));
}

export function setInterval(callback, delay = 1, ...args) {
  if (typeof callback !== "function") {
    throw new TypeError("Callback must be a function");
  }
  const ms = Math.max(1, Number(delay) || 1);
  return core.scheduleTimer(ms, true, () => callback(...args));
}

export function setImmediate(callback, ...args) {
  return setTimeout(callback, 0, ...args);
}

export function clearTimeout(id) {
  if (id !== undefined && id !== null) core.clearTimer(Number(id));
}

export function clearInterval(id) {
  clearTimeout(id);
}

export function clearImmediate(id) {
  clearTimeout(id);
}

export default {
  setTimeout,
  setInterval,
  setImmediate,
  clearTimeout,
  clearInterval,
  clearImmediate,
};
