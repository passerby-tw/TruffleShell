import { __get } from "jvk:_bootstrap";

const raw = __get("tbox");

export function appletName() {
  return String(raw.appletName());
}

export function appletArgs() {
  return Array.from(raw.appletArgs());
}

export function processList() {
  return raw.processList();
}

export function requestShutdown() {
  return raw.requestShutdown();
}
