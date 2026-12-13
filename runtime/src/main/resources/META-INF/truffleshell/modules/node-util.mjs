/** Pure ECMAScript node:util (libnode). Zero Host primitives. */

export function inspect(value) {
  if (typeof value === "string") return value;
  if (value === null) return "null";
  if (value === undefined) return "undefined";
  if (typeof value === "object") {
    try {
      return JSON.stringify(value);
    } catch {
      return String(value);
    }
  }
  return String(value);
}

export function format(first, ...rest) {
  if (typeof first !== "string") {
    return [first, ...rest].map(inspect).join(" ");
  }
  let idx = 0;
  let out = first.replace(/%[sdifjoO%]/g, (spec) => {
    if (spec === "%%") return "%";
    if (idx >= rest.length) return spec;
    const val = rest[idx++];
    if (spec === "%s") return String(val);
    if (spec === "%d" || spec === "%i") return String(Number(val));
    if (spec === "%f") return String(parseFloat(val));
    return inspect(val);
  });
  while (idx < rest.length) {
    out += " " + inspect(rest[idx++]);
  }
  return out;
}

export default { format, inspect };
