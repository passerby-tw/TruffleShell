export const sep = "/";

export function isAbsolute(p) {
  return typeof p === "string" && p.startsWith("/");
}

export function normalize(p) {
  const input = String(p ?? "");
  if (input.length === 0) return ".";
  const absolute = input.startsWith("/");
  const parts = input.split("/");
  const out = [];
  for (const part of parts) {
    if (!part || part === ".") continue;
    if (part === "..") {
      if (out.length > 0 && out[out.length - 1] !== "..") {
        out.pop();
      } else if (!absolute) {
        out.push("..");
      }
    } else {
      out.push(part);
    }
  }
  const joined = out.join("/");
  if (absolute) return "/" + joined;
  return joined.length > 0 ? joined : ".";
}

export function join(...segments) {
  return normalize(segments.filter((s) => s && s.length > 0).join("/"));
}

export function resolve(...segments) {
  let acc = "";
  for (let i = segments.length - 1; i >= 0; i--) {
    const seg = String(segments[i] ?? "");
    if (!seg) continue;
    acc = acc ? seg + "/" + acc : seg;
    if (seg.startsWith("/")) break;
  }
  return normalize(acc || "/");
}

export function dirname(p) {
  const n = normalize(p);
  if (n === "/") return "/";
  const idx = n.lastIndexOf("/");
  if (idx < 0) return ".";
  if (idx === 0) return "/";
  return n.slice(0, idx);
}

export function basename(p) {
  const n = normalize(p);
  if (n === "/") return "";
  const idx = n.lastIndexOf("/");
  return idx < 0 ? n : n.slice(idx + 1);
}

export default { sep, isAbsolute, normalize, join, resolve, dirname, basename };
