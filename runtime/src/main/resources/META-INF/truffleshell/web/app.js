(() => {
  "use strict";

  const SESSION_KEY = "truffleshell.web.bearer";
  const MAX_TEXT_UNITS = 256 * 1024; // UTF-16 code units per VT
  const MAX_RUN_UNITS = 4096;
  const MAX_RUNS = 4000;
  const MAX_CLOSED_TABS = 8;
  const loginView = document.getElementById("login-view");
  const loginStatus = document.getElementById("login-status");
  const consoleView = document.getElementById("console-view");
  const vtTabsEl = document.getElementById("vt-tabs");
  const screenEl = document.getElementById("screen");
  const connStatusEl = document.getElementById("conn-status");
  const inputForm = document.getElementById("input-form");
  const inputLine = document.getElementById("input-line");
  const btnNewVt = document.getElementById("btn-new-vt");
  const btnCtrlC = document.getElementById("btn-ctrl-c");
  const btnCloseVt = document.getElementById("btn-close-vt");

  let bearer = null;
  let activeVtId = null;
  let composing = false;
  let sseAbort = null;
  let reconnectTimer = null;
  const vts = new Map();
  let dismissedThrough = 0;
  let renderScheduled = false;
  let resizeTimer;

  function setLoginError(msg) {
    loginStatus.textContent = msg;
    loginStatus.classList.add("error");
  }

  function setConnBadge(text, cls) {
    connStatusEl.textContent = text;
    connStatusEl.className = "conn-badge" + (cls ? " " + cls : "");
  }

  function decodeBase64Bytes(b64) {
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
  }

  function getOrCreateVt(info) {
    let vt = vts.get(info.vtId);
    if (!vt) {
      vt = {
        vtId: info.vtId,
        label: info.label || `tty${info.vtId}`,
        state: info.state || "RUNNING",
        lastSeq: 0,
        decOut: new TextDecoder("utf-8", { fatal: false }),
        decErr: new TextDecoder("utf-8", { fatal: false }),
        ansiEsc: "",
        ansiFg: "",
        ansiBold: false,
        runs: [], // [{ text, cls }]
        textUnits: 0,
        draft: "",
      };
      vts.set(info.vtId, vt);
    } else {
      if (info.label) vt.label = info.label;
      // A terminal event can arrive before the POST response.
      if (info.state && !isFinished(vt)) vt.state = info.state;
    }
    return vt;
  }

  function resetVtDecoderState(vt) {
    vt.decOut = new TextDecoder("utf-8", { fatal: false });
    vt.decErr = new TextDecoder("utf-8", { fatal: false });
    vt.ansiEsc = "";
    vt.ansiFg = "";
    vt.ansiBold = false;
  }

  function clearVtScreen(vt) {
    vt.runs = [];
    vt.textUnits = 0;
  }

  function currentRunClass(vt, isErr) {
    const classes = [];
    if (isErr) classes.push("ansi-err");
    if (vt.ansiBold) classes.push("ansi-bold");
    if (vt.ansiFg) classes.push(vt.ansiFg);
    return classes.join(" ");
  }

  function appendCharToVt(vt, ch, cls) {
    const last = vt.runs[vt.runs.length - 1];
    if (ch === "\b") {
      if (!last) return;
      const end = last.text.charCodeAt(last.text.length - 1);
      const units = end >= 0xdc00 && end <= 0xdfff ? 2 : 1;
      last.text = last.text.slice(0, -units);
      vt.textUnits -= units;
      if (!last.text) vt.runs.pop();
      return;
    }
    if (ch === "\r") return;
    if (last && last.cls === cls && last.text.length + ch.length <= MAX_RUN_UNITS) {
      last.text += ch;
    } else {
      vt.runs.push({ text: ch, cls });
    }
    vt.textUnits += ch.length;
    // Drop complete chunks, including for a long stream without color changes.
    if (vt.runs.length > MAX_RUNS || vt.textUnits > MAX_TEXT_UNITS) {
      let count = 0;
      do {
        vt.textUnits -= vt.runs[count++].text.length;
      } while (vt.runs.length - count > MAX_RUNS * 0.9 || vt.textUnits > MAX_TEXT_UNITS * 0.9);
      vt.runs.splice(0, count);
    }
  }

  function applySgr(vt, params) {
    const codes = params === "" ? [0] : params.split(";").map((x) => parseInt(x, 10) || 0);
    for (const code of codes) {
      if (code === 0) {
        vt.ansiFg = "";
        vt.ansiBold = false;
      } else if (code === 1) {
        vt.ansiBold = true;
      } else if (code === 22) {
        vt.ansiBold = false;
      } else if (code >= 30 && code <= 37) {
        vt.ansiFg = `ansi-fg-${code}`;
      } else if (code === 39) {
        vt.ansiFg = "";
      }
    }
  }

  function feedText(vt, text, isErr) {
    for (const ch of text) {
      if (vt.ansiEsc.length > 0) {
        vt.ansiEsc += ch;
        if (vt.ansiEsc.length === 2 && ch !== "[") {
          vt.ansiEsc = "";
          continue;
        }
        if (vt.ansiEsc.length >= 3 && ((ch >= "A" && ch <= "Z") || (ch >= "a" && ch <= "z"))) {
          const params = vt.ansiEsc.slice(2, -1);
          if (ch === "J" && (params === "2" || params === "3")) {
            clearVtScreen(vt);
          } else if (ch === "m") {
            applySgr(vt, params);
          }
          // Cursor home (H) and unsupported CSI sequences are safely ignored.
          vt.ansiEsc = "";
        } else if (vt.ansiEsc.length > 32) {
          vt.ansiEsc = "";
        }
        continue;
      }
      if (ch === "\x1b") {
        vt.ansiEsc = "\x1b";
        continue;
      }
      appendCharToVt(vt, ch, currentRunClass(vt, isErr));
    }
  }

  function isFinished(vt) {
    return vt.state === "CLOSED" || vt.state === "CLEANUP_FAILED";
  }

  function liveTabs() {
    return Array.from(vts.values())
      .filter(vt => vt.state === "RUNNING")
      .sort((a, b) => a.vtId - b.vtId);
  }

  function forgetClosed(vt) {
    // Web VT IDs are monotonic. Do not recreate dismissed tabs on SSE replay.
    dismissedThrough = Math.max(dismissedThrough, vt.vtId);
    vts.delete(vt.vtId);
  }

  function renderTabs() {
    const closed = Array.from(vts.values()).filter(vt => vt.state === "CLOSED");
    while (closed.length > MAX_CLOSED_TABS) {
      const index = closed.findIndex(vt => vt.vtId !== activeVtId);
      forgetClosed(closed.splice(index, 1)[0]);
    }
    const active = vts.get(activeVtId);
    inputLine.disabled = active?.state !== "RUNNING";
    inputForm.querySelector("button").disabled = inputLine.disabled;
    btnCtrlC.disabled = inputLine.disabled;
    btnCloseVt.disabled = inputLine.disabled && active?.state !== "CLOSED";
    btnCloseVt.textContent = active?.state === "CLOSED" ? "Dismiss" : "Close";
    vtTabsEl.textContent = "";
    const sorted = Array.from(vts.values()).sort((a, b) => a.vtId - b.vtId);
    for (const vt of sorted) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.role = "tab";
      btn.setAttribute("aria-selected", String(vt.vtId === activeVtId));
      btn.className = "vt-tab"
        + (vt.vtId === activeVtId ? " active" : "")
        + (vt.state === "CLOSED" ? " closed" : "");
      btn.textContent = vt.state === "CLEANUP_FAILED" ? vt.label + " (cleanup failed)" : vt.label;
      btn.addEventListener("click", () => selectVt(vt.vtId));
      vtTabsEl.appendChild(btn);
    }
  }

  function renderActiveScreen() {
    const vt = vts.get(activeVtId);
    screenEl.textContent = "";
    if (!vt) return;
    const frag = document.createDocumentFragment();
    for (const run of vt.runs) {
      const span = document.createElement("span");
      if (run.cls) span.className = run.cls;
      span.textContent = run.text;
      frag.appendChild(span);
    }
    screenEl.appendChild(frag);
    screenEl.scrollTop = screenEl.scrollHeight;
  }

  function selectVt(vtId) {
    const previous = vts.get(activeVtId);
    if (previous) previous.draft = inputLine.value;
    activeVtId = vtId;
    inputLine.value = vts.get(vtId)?.draft || "";
    renderTabs();
    renderActiveScreen();
    inputLine.focus();
  }

  async function apiFetch(path, options = {}) {
    const headers = Object.assign({}, options.headers || {});
    if (bearer) headers.Authorization = `Bearer ${bearer}`;
    return fetch(path, Object.assign({}, options, { headers }));
  }

  function screenSize() {
    const style = getComputedStyle(screenEl);
    const canvas = document.createElement("canvas").getContext("2d");
    canvas.font = style.fontSize + " " + style.fontFamily;
    const width = screenEl.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
    const height = screenEl.clientHeight - parseFloat(style.paddingTop) - parseFloat(style.paddingBottom);
    return {
      columns: Math.max(1, Math.min(500, Math.floor(width / canvas.measureText("0").width))),
      rows: Math.max(1, Math.min(200, Math.floor(height / parseFloat(style.lineHeight)))),
    };
  }

  function scheduleResize() {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => {
      if (!screenEl.clientWidth || !screenEl.clientHeight) return;
      const body = JSON.stringify(screenSize());
      for (const vt of liveTabs()) resizeVt(vt, body);
    }, 100);
  }

  async function resizeVt(vt, body) {
    vt.requestedSize = body;
    if (vt.resizing || vt.size === body) return;
    vt.resizing = true;
    try {
      const res = await apiFetch(`/api/vt/${vt.vtId}/resize`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body,
      });
      if (res.ok) vt.size = body;
    } catch {
      // Retry on the next resize or reconnect.
    } finally {
      vt.resizing = false;
      if (vt.requestedSize !== body && vt.state === "RUNNING") resizeVt(vt, vt.requestedSize);
    }
  }

  async function createVt() {
    const body = JSON.stringify(screenSize());
    const res = await apiFetch("/api/vt", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body,
    });
    if (!res.ok) {
      const txt = await res.text();
      alert(`Failed to create VT (${res.status}): ${txt}`);
      return null;
    }
    const info = await res.json();
    const vt = getOrCreateVt(info);
    vt.size = body;
    selectVt(vt.vtId);
    scheduleResize();
    return vt;
  }

  async function sendInput(vtId, text) {
    if (!vtId) return;
    const bytes = new TextEncoder().encode(text);
    const res = await apiFetch(`/api/vt/${vtId}/input`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream" },
      body: bytes,
    });
    if (!res.ok && activeVtId === vtId) {
      const vt = vts.get(vtId);
      if (vt) {
        feedText(vt, `\n[input rejected: HTTP ${res.status}]\n`, true);
        renderActiveScreen();
      }
    }
  }

  async function sendInterrupt(vtId) {
    if (!vtId) return;
    await apiFetch(`/api/vt/${vtId}/interrupt`, { method: "POST" });
  }

  async function closeVt(vtId) {
    const vt = vts.get(vtId);
    if (!vt) return;
    if (vt.state === "CLOSED") {
      forgetClosed(vt);
      selectVt(liveTabs()[0]?.vtId ?? vts.keys().next().value ?? null);
      return;
    }
    if (vt.state !== "RUNNING") return;
    const res = await apiFetch(`/api/vt/${vtId}`, { method: "DELETE" });
    if (!res.ok) {
      if (!isFinished(vt)) {
        feedText(vt, `\n[close request failed: HTTP ${res.status}]\n`, true);
        renderActiveScreen();
      }
      return;
    }
    const data = await res.json();
    if (data.status === "CLOSING" && !isFinished(vt)) {
      vt.state = "CLOSING";
      renderTabs();
    } else if (data.status === "CONFIRM_LAST") {
      const shutdown = window.confirm(
        "This is the last terminal frontend. Shut down TruffleShell and stop all running programs?"
      );
      await apiFetch(`/api/vt/${vtId}/decision`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          token: data.token,
          decision: shutdown ? "SHUTDOWN" : "CONTINUE",
        }),
      });
    }
  }

  function handleSseEvent(ev) {
    if (ev.vtId <= dismissedThrough && !vts.has(ev.vtId)) return;
    const vt = getOrCreateVt({ vtId: ev.vtId });
    if (ev.seq <= vt.lastSeq) return;
    if (ev.type === "gap") {
      resetVtDecoderState(vt);
      feedText(vt, `\n[output gap: resumed at seq ${ev.data}]\n`, true);
      vt.lastSeq = Number(ev.data) - 1;
    } else if (ev.type === "out" || ev.type === "err") {
      const bytes = decodeBase64Bytes(ev.data);
      const text = (ev.type === "err" ? vt.decErr : vt.decOut).decode(bytes, { stream: true });
      feedText(vt, text, ev.type === "err");
      vt.lastSeq = ev.seq;
    } else if (ev.type === "closed" || ev.type === "cleanup_failed") {
      const failed = ev.type === "cleanup_failed";
      vt.state = failed ? "CLEANUP_FAILED" : "CLOSED";
      vt.lastSeq = ev.seq;
      resetVtDecoderState(vt);
      feedText(vt, failed ? "\n[terminal cleanup failed]\n" : "\n[terminal closed]\n", true);
      renderTabs();
    }
    if (vt.vtId === activeVtId && !renderScheduled) {
      renderScheduled = true;
      requestAnimationFrame(() => {
        renderScheduled = false;
        renderActiveScreen();
      });
    }
  }

  async function connectSse() {
    if (sseAbort) sseAbort.abort();
    const controller = new AbortController();
    sseAbort = controller;
    const cursorPairs = [];
    for (const vt of vts.values()) {
      cursorPairs.push(`${vt.vtId}:${vt.lastSeq}`);
    }
    const query = cursorPairs.length > 0 ? `?cursors=${cursorPairs.join(",")}` : "";
    setConnBadge("connecting", "");
    try {
      const res = await apiFetch(`/api/events${query}`, {
        method: "GET",
        headers: { Accept: "text/event-stream" },
        signal: controller.signal,
      });
      if (!res.ok) {
        if (res.status >= 500) throw new Error("SSE temporarily unavailable");
        setConnBadge(`error ${res.status}`, "err");
        return;
      }
      setConnBadge("connected", "ok");
      scheduleResize();
      const reader = res.body.getReader();
      const decoder = new TextDecoder("utf-8");
      let buf = "";
      while (true) {
        const { value, done } = await reader.read();
        if (done || sseAbort !== controller) break;
        buf += decoder.decode(value, { stream: true });
        let idx;
        while ((idx = buf.indexOf("\n\n")) !== -1) {
          const block = buf.slice(0, idx);
          buf = buf.slice(idx + 2);
          for (const line of block.split("\n")) {
            if (line.startsWith("data: ")) {
              try {
                handleSseEvent(JSON.parse(line.slice(6)));
              } catch (_) {}
            }
          }
        }
      }
      if (sseAbort === controller) {
        setConnBadge("disconnected", "err");
        reconnectTimer = setTimeout(connectSse, 1000);
      }
    } catch (err) {
      if (err && err.name === "AbortError") return;
      if (sseAbort === controller) {
        setConnBadge("reconnecting", "");
        reconnectTimer = setTimeout(connectSse, 1000);
      }
    }
  }

  async function enterConsole() {
    loginView.classList.add("hidden");
    consoleView.classList.remove("hidden");
    const listRes = await apiFetch("/api/vt");
    if (!listRes.ok) {
      sessionStorage.removeItem(SESSION_KEY);
      bearer = null;
      consoleView.classList.add("hidden");
      loginView.classList.remove("hidden");
      setLoginError("Session expired or revoked. Restart TruffleShell to get a new login URL.");
      return;
    }
    const existing = await listRes.json();
    for (const info of existing) getOrCreateVt(info);
    if (existing.length > 0) {
      selectVt(liveTabs()[0]?.vtId ?? existing[0].vtId);
    } else {
      await createVt();
    }
    connectSse();
  }

  async function bootstrap() {
    let token = null;
    if (window.location.hash && window.location.hash.startsWith("#token=")) {
      token = window.location.hash.slice("#token=".length);
      history.replaceState(null, "", window.location.pathname);
    }
    if (token) {
      loginStatus.textContent = "Exchanging one-time login token...";
      const res = await fetch("/api/session", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ token }),
      });
      if (!res.ok) {
        setLoginError("Invalid, expired, or already used login token. Restart TruffleShell.");
        return;
      }
      const data = await res.json();
      bearer = data.bearer;
      sessionStorage.setItem(SESSION_KEY, bearer);
      await enterConsole();
      return;
    }
    const saved = sessionStorage.getItem(SESSION_KEY);
    if (saved) {
      bearer = saved;
      await enterConsole();
      return;
    }
    setLoginError("Open the full URL printed by TruffleShell (with #token=...) to log in.");
  }

  inputLine.addEventListener("compositionstart", () => { composing = true; });
  inputLine.addEventListener("compositionend", () => { composing = false; });

  inputForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    if (composing || !activeVtId) return;
    const text = inputLine.value;
    inputLine.value = "";
    await sendInput(activeVtId, text + "\n");
  });

  new ResizeObserver(scheduleResize).observe(screenEl);
  btnNewVt.addEventListener("click", async () => {
    btnNewVt.disabled = true;
    try {
      await createVt();
    } finally {
      btnNewVt.disabled = false;
    }
  });
  btnCtrlC.addEventListener("click", () => sendInterrupt(activeVtId));
  btnCloseVt.addEventListener("click", () => closeVt(activeVtId));

  window.addEventListener("keydown", (e) => {
    if (e.altKey && !e.ctrlKey && !e.metaKey && e.key >= "1" && e.key <= "9") {
      const idx = parseInt(e.key, 10) - 1;
      const sorted = liveTabs();
      if (idx < sorted.length) {
        e.preventDefault();
        selectVt(sorted[idx].vtId);
      }
    } else if (e.ctrlKey && e.key.toLowerCase() === "c" && !window.getSelection().toString()) {
      if (activeVtId && document.activeElement === inputLine && inputLine.value.length === 0) {
        e.preventDefault();
        sendInterrupt(activeVtId);
      }
    }
  });

  window.addEventListener("beforeunload", () => {
    if (reconnectTimer) clearTimeout(reconnectTimer);
    if (sseAbort) sseAbort.abort();
  });

  bootstrap();
})();
