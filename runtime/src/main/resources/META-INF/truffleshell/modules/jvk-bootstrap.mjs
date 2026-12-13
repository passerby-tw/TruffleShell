const slots = new Map();
let sealed = false;

export function __bind(nameOrBridge, maybeBridge) {
  if (sealed) {
    throw new Error("ACCESS_DENIED: Bootstrap bridge is sealed");
  }
  const hasKey = arguments.length >= 2;
  const key = hasKey ? String(nameOrBridge) : "default";
  const value = hasKey ? maybeBridge : nameOrBridge;
  if (slots.has(key)) {
    throw new Error(`ACCESS_DENIED: Bootstrap slot already bound: ${key}`);
  }
  slots.set(key, value);
}

export function __get(name = "default") {
  const key = String(name);
  if (!slots.has(key)) {
    throw new Error(`ACCESS_DENIED: Bootstrap bridge unavailable: ${key}`);
  }
  const value = slots.get(key);
  slots.delete(key);
  return value;
}

export function __seal() {
  sealed = true;
  slots.clear();
}
