(() => {
  "use strict";

  const SESSION_KEY = "truffleshell.web.bearer";
  const MAX_CLOSED_TABS = 8;
  const INPUT_FLUSH_MS = 12;
  const MAX_POST_BYTES = 32 * 1024;
  const MAX_PENDING_UNITS = 256 * 1024;
  const inputEncoder = new TextEncoder();
  const RESIZE_DEBOUNCE_MS = 100;

  const loginView = document.getElementById("login-view");
  const loginStatus = document.getElementById("login-status");
  const consoleView = document.getElementById("console-view");
  const vtTabs = document.getElementById("vt-tabs");
  const screenEl = document.getElementById("screen");
  const connStatus = document.getElementById("conn-status");
  const btnNewVt = document.getElementById("btn-new-vt");
  const btnCtrlC = document.getElementById("btn-ctrl-c");
  const btnCloseVt = document.getElementById("btn-close-vt");

  let bearer = null;
  let activeVtId = null;
  let sseAbort = null;
  let reconnectTimer = null;
  let resizeTimer = null;
  let sessionLost = false;
  const vts = new Map();
  let dismissedThrough = 0;

  function setConn(text, cls) {
    connStatus.textContent = text;
    connStatus.className = "conn-badge" + (cls ? " " + cls : "");
  }

  function showLoginError(msg) {
    loginView.classList.remove("hidden");
    consoleView.classList.add("hidden");
    loginStatus.textContent = msg;
    loginStatus.classList.add("error");
  }

  function authHeaders(extra) {
    const h = Object.assign({}, extra || {});
    if (bearer) h["Authorization"] = "Bearer " + bearer;
    return h;
  }

  async function apiFetch(path, options) {
    const opts = Object.assign({}, options || {});
    opts.headers = authHeaders(opts.headers);
    const resp = await fetch(path, opts);
    if (resp.status === 403 && bearer && path !== "/api/session") {
      sessionLost = true;
      sessionStorage.removeItem(SESSION_KEY);
      if (sseAbort) sseAbort.abort();
      setConn("expired", "error");
      showLoginError("Session expired or revoked. Restart TruffleShell to start a new Web Console session.");
    }
    return resp;
  }

  function decodeBase64(b64) {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function ensureVt(vtId, label, state) {
    let vt = vts.get(vtId);
    if (vt) {
      if (label) vt.label = label;
      // The terminal event can arrive before the POST response.
      if (state && !isFinished(vt)) vt.state = state;
      return vt;
    }

    const pane = document.createElement("div");
    pane.className = "vt-pane hidden";
    pane.dataset.vtId = String(vtId);
    screenEl.appendChild(pane);

    const term = new window.Terminal({
      cursorBlink: true,
      convertEol: true,
      scrollback: 5000,
      fontFamily: 'ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, "Liberation Mono", monospace',
      fontSize: 14,
      theme: {
        background: "#0b0e12",
        foreground: "#e6edf3",
        cursor: "#58a6ff",
        selectionBackground: "rgba(88, 166, 255, 0.3)"
      }
    });
    const fit = new window.FitAddon.FitAddon();
    term.loadAddon(fit);
    term.open(pane);

    vt = {
      vtId,
      label: label || ("tty" + vtId),
      state: state || "RUNNING",
      lastSeq: 0,
      term,
      fit,
      pane,
      inputBuf: "",
      interruptPending: false,
      sending: false,
      flushTimer: null,
      outDec: new TextDecoder("utf-8"),
      errDec: new TextDecoder("utf-8")
    };

    term.onData((data) => {
      if (vt.state !== "RUNNING" || sessionLost) return;
      queueInput(vt, data);
    });

    vts.set(vtId, vt);
    renderTabs();
    return vt;
  }

  function queueInput(vt, data) {
    // Ctrl-C supersedes unsent keystrokes. Keep subsequent input behind the interrupt.
    const interrupt = data.lastIndexOf("\x03");
    if (interrupt >= 0) {
      vt.inputBuf = "";
      vt.interruptPending = true;
      data = data.slice(interrupt + 1);
    }
    if (vt.inputBuf.length + data.length > MAX_PENDING_UNITS) {
      vt.term.write("\r\n[input queue full: new input rejected]\r\n");
    } else {
      vt.inputBuf += data;
    }
    if (vt.sending) return;
    if (vt.interruptPending || /[\r\n]/.test(data) || vt.inputBuf.length >= MAX_POST_BYTES) {
      void flushInput(vt);
    } else if (vt.flushTimer === null) {
      vt.flushTimer = setTimeout(() => flushInput(vt), INPUT_FLUSH_MS);
    }
  }

  async function flushInput(vt) {
    clearTimeout(vt.flushTimer);
    vt.flushTimer = null;
    if (vt.sending) return;
    vt.sending = true;
    try {
      // One in-flight request per VT preserves order even when a paste spans POSTs.
      while ((vt.interruptPending || vt.inputBuf) && vt.state === "RUNNING" && !sessionLost) {
        const action = vt.interruptPending ? "interrupt" : "input";
        vt.interruptPending = false;
        let body;
        if (action === "input") {
          const buf = new Uint8Array(Math.min(MAX_POST_BYTES, vt.inputBuf.length * 3));
          const { read, written } = inputEncoder.encodeInto(vt.inputBuf, buf);
          body = buf.subarray(0, written);
          vt.inputBuf = vt.inputBuf.slice(read);
        }
        let error;
        try {
          const response = await apiFetch("/api/vt/" + vt.vtId + "/" + action, {
            method: "POST", body, signal: AbortSignal.timeout(5000)
          });
          if (!response.ok) error = "rejected: HTTP " + response.status;
        } catch (_) {
          error = "delivery unknown";
        }
        if (error && vt.state === "RUNNING") {
          // Never retry an ambiguous POST or run the remainder of a partial command.
          vt.inputBuf = "";
          vt.term.write("\r\n[" + action + " " + error + ". Pending input discarded.]\r\n");
        }
      }
    } finally {
      vt.sending = false;
    }
  }

  function isFinished(vt) {
    return vt.state === "CLOSED" || vt.state === "CLEANUP_FAILED";
  }

  function liveTabs() {
    return Array.from(vts.values()).filter(vt => vt.state === "RUNNING");
  }

  function pruneClosedTabs() {
    const closed = Array.from(vts.values()).filter((v) => v.state === "CLOSED");
    while (closed.length > MAX_CLOSED_TABS) {
      const oldest = closed.shift();
      dismissVt(oldest.vtId);
    }
  }

  function dismissVt(vtId) {
    const vt = vts.get(vtId);
    if (!vt) return;
    dismissedThrough = Math.max(dismissedThrough, vtId);
    if (vt.flushTimer !== null) clearTimeout(vt.flushTimer);
    try { vt.term.dispose(); } catch (_) {}
    vt.pane.remove();
    vts.delete(vtId);
    if (activeVtId === vtId) {
      activeVtId = liveTabs()[0]?.vtId ?? vts.keys().next().value ?? null;
    }
    renderTabs();
    if (activeVtId !== null) selectVt(activeVtId);
  }

  function renderTabs() {
    vtTabs.innerHTML = "";
    for (const vt of vts.values()) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.role = "tab";
      btn.className = "vt-tab"
        + (vt.vtId === activeVtId ? " active" : "")
        + (vt.state === "CLOSED" ? " closed" : "")
        + (vt.state === "CLEANUP_FAILED" ? " failed" : "");
      let suffix = "";
      if (vt.state === "CLOSED") suffix = " (closed)";
      else if (vt.state === "CLOSING") suffix = " (closing)";
      else if (vt.state === "CLEANUP_FAILED") suffix = " (cleanup failed)";
      btn.textContent = vt.label + suffix;
      btn.addEventListener("click", () => selectVt(vt.vtId));
      vtTabs.appendChild(btn);
    }
    const active = activeVtId !== null ? vts.get(activeVtId) : null;
    btnCtrlC.disabled = active?.state !== "RUNNING";
    btnCloseVt.disabled = btnCtrlC.disabled && active?.state !== "CLOSED";
    if (active && active.state === "CLOSED") {
      btnCloseVt.textContent = "Dismiss";
    } else {
      btnCloseVt.textContent = "Close";
    }
  }

  function selectVt(vtId) {
    activeVtId = vtId;
    for (const vt of vts.values()) {
      if (vt.vtId === vtId) {
        vt.pane.classList.remove("hidden");
        try {
          vt.fit.fit();
          vt.term.focus();
        } catch (_) {}
      } else {
        vt.pane.classList.add("hidden");
      }
    }
    renderTabs();
    scheduleResize();
  }

  function scheduleResize() {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(async () => {
      resizeTimer = null;
      // Hidden panes cannot be measured. Fit and publish their size on selection.
      const vt = vts.get(activeVtId);
      if (!vt || sessionLost) return;
      try {
        vt.fit.fit();
        if (vt.state !== "RUNNING") return;
        await apiFetch("/api/vt/" + vt.vtId + "/resize", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ columns: vt.term.cols, rows: vt.term.rows })
        });
      } catch (_) {}
    }, RESIZE_DEBOUNCE_MS);
  }

  function handleSseEvent(ev) {
    if (ev.vtId <= dismissedThrough && !vts.has(ev.vtId)) return;
    const vt = ensureVt(ev.vtId, null, null);
    if (ev.seq <= vt.lastSeq) return;
    vt.lastSeq = ev.seq;
    if (ev.type === "closed" || ev.type === "cleanup_failed") {
      clearTimeout(vt.flushTimer);
      vt.inputBuf = "";
      vt.interruptPending = false;
    }

    if (ev.type === "out") {
      const text = vt.outDec.decode(decodeBase64(ev.data), { stream: true });
      if (text) vt.term.write(text);
    } else if (ev.type === "err") {
      const text = vt.errDec.decode(decodeBase64(ev.data), { stream: true });
      if (text) vt.term.write(text);
    } else if (ev.type === "gap") {
      vt.outDec.decode();
      vt.errDec.decode();
      vt.term.write("\r\n\x1b[33m[output truncated: missed earlier events]\x1b[0m\r\n");
    } else if (ev.type === "closed") {
      const tailOut = vt.outDec.decode();
      const tailErr = vt.errDec.decode();
      if (tailOut) vt.term.write(tailOut);
      if (tailErr) vt.term.write(tailErr);
      vt.state = "CLOSED";
      vt.term.write("\r\n\x1b[90m[terminal closed]\x1b[0m\r\n");
      pruneClosedTabs();
      renderTabs();
    } else if (ev.type === "cleanup_failed") {
      vt.state = "CLEANUP_FAILED";
      vt.term.write("\r\n\x1b[31m[cleanup failed: inspect host diagnostics]\x1b[0m\r\n");
      renderTabs();
    }
  }

  async function connectSse() {
    if (sessionLost) return;
    if (sseAbort) sseAbort.abort();
    const ctrl = new AbortController();
    sseAbort = ctrl;

    const cursors = [];
    for (const vt of vts.values()) {
      if (vt.lastSeq > 0) cursors.push(vt.vtId + ":" + vt.lastSeq);
    }
    const query = cursors.length ? "?cursors=" + encodeURIComponent(cursors.join(",")) : "";
    setConn("connecting", "");

    try {
      const resp = await apiFetch("/api/events" + query, {
        headers: { "Accept": "text/event-stream" },
        signal: ctrl.signal
      });
      if (!resp.ok || !resp.body) {
        if (!sessionLost) scheduleReconnect();
        return;
      }
      setConn("connected", "connected");
      const reader = resp.body.getReader();
      const dec = new TextDecoder("utf-8");
      let buf = "";
      while (!ctrl.signal.aborted && !sessionLost) {
        const { value, done } = await reader.read();
        if (done) break;
        buf += dec.decode(value, { stream: true });
        let idx;
        while ((idx = buf.indexOf("\n\n")) !== -1) {
          const frame = buf.slice(0, idx);
          buf = buf.slice(idx + 2);
          for (const line of frame.split("\n")) {
            if (line.startsWith("data: ")) {
              try {
                handleSseEvent(JSON.parse(line.slice(6)));
              } catch (_) {}
            }
          }
        }
      }
    } catch (_) {
      if (ctrl.signal.aborted) return;
    }
    if (!sessionLost) scheduleReconnect();
  }

  function scheduleReconnect() {
    if (reconnectTimer !== null || sessionLost) return;
    setConn("reconnecting", "reconnecting");
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      connectSse();
    }, 1000);
  }

  async function createVt() {
    const tempCols = 80;
    const tempRows = 24;
    const resp = await apiFetch("/api/vt", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ columns: tempCols, rows: tempRows })
    });
    if (!resp.ok) {
      const err = await resp.json().catch(() => ({}));
      setConn(err.message || ("HTTP " + resp.status), "error");
      return;
    }
    const created = await resp.json();
    const vt = ensureVt(created.vtId, created.label, created.state);
    selectVt(vt.vtId);
  }

  async function closeActiveVt() {
    if (activeVtId === null) return;
    const vt = vts.get(activeVtId);
    if (!vt) return;
    if (vt.state === "CLOSED") {
      dismissVt(vt.vtId);
      return;
    }
    const resp = await apiFetch("/api/vt/" + vt.vtId, { method: "DELETE" });
    if (!resp.ok) return;
    const data = await resp.json().catch(() => ({}));
    if (data.status === "CLOSING" && !isFinished(vt)) {
      vt.state = "CLOSING";
      renderTabs();
    } else if (data.status === "CONFIRM_LAST") {
      const shutdown = window.confirm(
        "This is the last usable terminal frontend. Shut down TruffleShell and stop all running programs?"
      );
      await apiFetch("/api/vt/" + vt.vtId + "/decision", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          token: data.token,
          decision: shutdown ? "SHUTDOWN" : "CONTINUE"
        })
      });
    }
  }

  btnNewVt.addEventListener("click", () => createVt());
  btnCtrlC.addEventListener("click", () => {
    const vt = vts.get(activeVtId);
    if (vt?.state !== "RUNNING" || sessionLost) return;
    queueInput(vt, "\x03");
    vt.term.focus();
  });
  btnCloseVt.addEventListener("click", () => closeActiveVt());

  window.addEventListener("keydown", (ev) => {
    if (!ev.altKey || ev.ctrlKey || ev.metaKey || !/^[1-9]$/.test(ev.key)) return;
    const target = liveTabs()[Number(ev.key) - 1];
    if (!target) return;
    ev.preventDefault();
    ev.stopPropagation();
    selectVt(target.vtId);
  }, true);

  window.addEventListener("resize", scheduleResize);

  async function bootstrap() {
    const hash = window.location.hash || "";
    const match = hash.match(/token=([0-9a-fA-F]+)/);
    if (match) {
      history.replaceState(null, "", window.location.pathname + window.location.search);
      loginStatus.textContent = "Exchanging one-time login token...";
      const resp = await fetch("/api/session", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ token: match[1] })
      });
      if (!resp.ok) {
        showLoginError("Login token rejected or expired. Restart TruffleShell to get a new URL.");
        return;
      }
      const data = await resp.json();
      bearer = data.bearer;
      sessionStorage.setItem(SESSION_KEY, bearer);
    } else {
      bearer = sessionStorage.getItem(SESSION_KEY);
      if (!bearer) {
        showLoginError("Open the one-time URL printed by TruffleShell (--web).");
        return;
      }
    }

    loginView.classList.add("hidden");
    consoleView.classList.remove("hidden");

    const listResp = await apiFetch("/api/vt");
    if (!listResp.ok) return;
    const listData = await listResp.json();
    for (const item of listData) {
      ensureVt(item.vtId, item.label, item.state);
    }
    // The SSE reader lives for the session. Do not wait for EOF to open the first VT.
    void connectSse();
    if (vts.size > 0) {
      selectVt(liveTabs()[0]?.vtId ?? vts.keys().next().value);
    } else {
      await createVt();
    }
  }

  bootstrap().catch(() => {
    showLoginError("Failed to initialize Web Console.");
  });
})();
