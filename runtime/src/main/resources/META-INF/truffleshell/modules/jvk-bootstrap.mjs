let bound = null;
let consumed = false;

export function __bind(bridge) {
  if (bound !== null) {
    throw new Error("ACCESS_DENIED: Bootstrap bridge already bound");
  }
  bound = bridge;
}

export function __get() {
  if (bound === null || consumed) {
    throw new Error("ACCESS_DENIED: Bootstrap bridge unavailable");
  }
  consumed = true;
  const ref = bound;
  bound = null;
  return ref;
}
