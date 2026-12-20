package org.espressh.runtime;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.VirtualTerminalService;

/**
 * Localhost-only Web Console frontend over TruffleShell's existing {@link VirtualTerminalService}.
 * Uses the JDK's {@link HttpServer}, a multiplexed SSE output stream, JLine editing and
 * locally packaged xterm.js assets.
 */
public final class WebConsole implements AutoCloseable {
  static final int MAX_VTS_PER_SESSION = 8;
  static final long LOGIN_TOKEN_TTL_MILLIS = TimeUnit.MINUTES.toMillis(5);
  static final long DISCONNECT_GRACE_SECONDS = 30L;
  static final long WRITE_TIMEOUT_SECONDS = 10L;
  static final long HEARTBEAT_SECONDS = 10L;

  private static final String CSP_HEADER =
      "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; "
          + "frame-ancestors 'none'; base-uri 'none'; form-action 'none'";
  private static final String WEB_RESOURCE_BASE = "META-INF/truffleshell/web/";

  private static final Pattern JSON_STR_PATTERN =
      Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
  private static final Pattern JSON_INT_PATTERN =
      Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?\\d+)");

  private static final Set<String> ACE_ALLOWED_FILES =
      Set.of(
          "ace.js",
          "ext-searchbox.js",
          "theme-tomorrow_night.js",
          "mode-java.js",
          "mode-javascript.js",
          "mode-json.js",
          "mode-markdown.js",
          "mode-python.js",
          "mode-sh.js",
          "mode-text.js");

  private final JVK kernel;
  private final LaunchRequest initRequest;
  private final PrintStream diagnostics;
  private final HttpServer server;
  private final int actualPort;
  private final String expectedHost;
  private final String expectedOrigin;
  private final WebFileService fileService;
  private final Map<String, byte[]> aceAssets;
  private final byte[] indexHtml;
  private final byte[] appJs;
  private final byte[] styleCss;
  private final byte[] xtermJs;
  private final byte[] xtermCss;
  private final byte[] addonFitJs;

  private final ExecutorService httpExecutor =
      Executors.newCachedThreadPool(
          r -> {
            Thread t = new Thread(r, "jvk-web-http");
            t.setDaemon(true);
            return t;
          });
  private final ScheduledExecutorService timer =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "jvk-web-timer");
            t.setDaemon(true);
            return t;
          });

  private final byte[] loginTokenBytes;
  private final long loginExpiresAtMillis;
  private final AtomicBoolean loginConsumed = new AtomicBoolean();
  private volatile byte[] sessionBearerBytes;
  private volatile boolean sessionRevoked;

  private final AtomicLong nextVtId = new AtomicLong(1L);
  private final Map<Long, WebTerminalSession> sessions = new ConcurrentHashMap<>();
  private final Map<Long, WebTerminalSession> sessionsByTerminalId = new ConcurrentHashMap<>();
  private final Object sseLock = new Object();
  // Only the owning handler closes its response. Closing a blocked response from
  // the timer or shutdown thread can block that thread on the same socket write.
  private static final class SseWriter {
    final Thread thread = Thread.currentThread();
    volatile long writingSince;
  }

  private volatile SseWriter activeWriter;
  private boolean outputSignal;
  private long disconnectedSince;
  private final AtomicBoolean closed = new AtomicBoolean();

  public WebConsole(JVK kernel, LaunchRequest initRequest, int requestedPort, PrintStream diagnostics)
      throws IOException {
    this.kernel = kernel;
    this.initRequest = initRequest;
    this.diagnostics = diagnostics;
    this.indexHtml = loadResource(WEB_RESOURCE_BASE + "index.html");
    this.appJs = loadResource(WEB_RESOURCE_BASE + "app.js");
    this.styleCss = loadResource(WEB_RESOURCE_BASE + "style.css");

    if (!isJlineAvailable()) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR,
          "Web console requires JLine sidecar JARs in lib/ (build with -Pall,web-xterm)");
    }
    Path artifact = initRequest.classpath().isEmpty() ? null : initRequest.classpath().get(0);
    Path shareWeb = resolveShareWeb(artifact);
    if (shareWeb == null) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR,
          "Web console requires xterm.js assets in share/web/ (build with -Pall,web-xterm)");
    }
    this.xtermJs = Files.readAllBytes(shareWeb.resolve("xterm.js"));
    this.xtermCss = Files.readAllBytes(shareWeb.resolve("xterm.css"));
    this.addonFitJs = Files.readAllBytes(shareWeb.resolve("addon-fit.js"));
    this.fileService = new WebFileService(initRequest.cwd());
    this.aceAssets = loadAceAssets(shareWeb.resolve("ace"));

    SecureRandom rng = new SecureRandom();
    byte[] rawLogin = new byte[16];
    rng.nextBytes(rawLogin);
    this.loginTokenBytes = hex(rawLogin).getBytes(StandardCharsets.US_ASCII);
    this.loginExpiresAtMillis = System.currentTimeMillis() + LOGIN_TOKEN_TTL_MILLIS;

    InetSocketAddress bindAddr = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort);
    this.server = HttpServer.create(bindAddr, 0);
    this.actualPort = server.getAddress().getPort();
    this.expectedHost = "127.0.0.1:" + actualPort;
    this.expectedOrigin = "http://" + expectedHost;

    server.setExecutor(httpExecutor);
    server.createContext("/", this::handleRoot);
    server.createContext("/app.js", ex -> serveStatic(ex, "application/javascript; charset=utf-8", appJs));
    server.createContext("/style.css", ex -> serveStatic(ex, "text/css; charset=utf-8", styleCss));
    server.createContext("/vendor/xterm.js", ex -> serveStatic(ex, "application/javascript; charset=utf-8", xtermJs));
    server.createContext("/vendor/xterm.css", ex -> serveStatic(ex, "text/css; charset=utf-8", xtermCss));
    server.createContext("/vendor/addon-fit.js", ex -> serveStatic(ex, "application/javascript; charset=utf-8", addonFitJs));
    server.createContext("/vendor/ace/", this::handleAceAsset);
    server.createContext("/api/file", this::handleFile);
    server.createContext("/api/session", this::handleSessionExchange);
    server.createContext("/api/events", this::handleEvents);
    server.createContext("/api/vt", this::handleVt);
  }

  public void start() {
    kernel.setEditorOpener(this::openEditorForTerminal);
    timer.scheduleWithFixedDelay(this::checkDeadlines, 1, 1, TimeUnit.SECONDS);
    server.start();
    diagnostics.println("Web console: " + url());
  }

  private boolean openEditorForTerminal(long terminalId, String path) {
    if (closed.get() || sessionRevoked) return false;
    WebTerminalSession vt = sessionsByTerminalId.get(terminalId);
    if (vt == null || vt.state() != WebTerminalSession.State.RUNNING) return false;
    return vt.enqueueEditorOpen(path);
  }

  public int port() {
    return actualPort;
  }

  public String url() {
    return expectedOrigin + "/#token=" + new String(loginTokenBytes, StandardCharsets.US_ASCII);
  }

  private void notifyOutput() {
    synchronized (sseLock) {
      outputSignal = true;
      sseLock.notifyAll();
    }
  }

  private void applySecurityHeaders(Headers headers) {
    headers.set("Cache-Control", "no-store");
    headers.set("X-Content-Type-Options", "nosniff");
    headers.set("Referrer-Policy", "no-referrer");
    headers.set("Content-Security-Policy", CSP_HEADER);
  }

  private boolean checkHostAndOrigin(HttpExchange ex, boolean requireOrigin) throws IOException {
    List<String> hosts = ex.getRequestHeaders().get("Host");
    if (hosts == null || hosts.size() != 1 || !expectedHost.equals(hosts.get(0))) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Host must be " + expectedHost + "\"}");
      return false;
    }
    List<String> origins = ex.getRequestHeaders().get("Origin");
    if (origins != null && !origins.isEmpty()) {
      if (origins.size() != 1 || !expectedOrigin.equals(origins.get(0))) {
        sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Origin mismatch\"}");
        return false;
      }
    } else if (requireOrigin) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Origin header required\"}");
      return false;
    }
    return true;
  }

  private boolean checkBearer(HttpExchange ex) throws IOException {
    byte[] expected = sessionBearerBytes;
    if (expected == null || sessionRevoked || closed.get()) {
      return rejectBearer(ex, "No active session");
    }
    String auth = ex.getRequestHeaders().getFirst("Authorization");
    if (auth == null || !auth.startsWith("Bearer ")) {
      return rejectBearer(ex, "Bearer token required");
    }
    byte[] provided = auth.substring("Bearer ".length()).getBytes(StandardCharsets.US_ASCII);
    if (provided.length != expected.length || !MessageDigest.isEqual(expected, provided)) {
      return rejectBearer(ex, "Invalid bearer token");
    }
    return true;
  }

  private static boolean rejectBearer(HttpExchange ex, String message) throws IOException {
    // A file permission error can also return 403, but does not invalidate the session.
    ex.getResponseHeaders().set("WWW-Authenticate", "Bearer");
    sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"" + escapeJson(message) + "\"}");
    return false;
  }

  private void handleRoot(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath();
    if (!"/".equals(path)) {
      applySecurityHeaders(ex.getResponseHeaders());
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }
    serveStatic(ex, "text/html; charset=utf-8", indexHtml);
  }

  private void serveStatic(HttpExchange ex, String contentType, byte[] body) throws IOException {
    applySecurityHeaders(ex.getResponseHeaders());
    if (!"GET".equals(ex.getRequestMethod())) {
      sendJson(ex, 405, "{\"error\":\"METHOD_NOT_ALLOWED\"}");
      return;
    }
    if (!checkHostAndOrigin(ex, false)) return;
    ex.getResponseHeaders().set("Content-Type", contentType);
    ex.sendResponseHeaders(200, body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private void handleSessionExchange(HttpExchange ex) throws IOException {
    applySecurityHeaders(ex.getResponseHeaders());
    if (!"POST".equals(ex.getRequestMethod())) {
      sendJson(ex, 405, "{\"error\":\"METHOD_NOT_ALLOWED\"}");
      return;
    }
    if (!checkHostAndOrigin(ex, true)) return;
    if (closed.get() || sessionRevoked) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Web console closed\"}");
      return;
    }
    byte[] body = readBoundedBody(ex, 4096);
    if (body == null) {
      sendJson(ex, 413, "{\"error\":\"PAYLOAD_TOO_LARGE\"}");
      return;
    }
    Map<String, String> fields = parseJsonStrings(new String(body, StandardCharsets.UTF_8));
    String token = fields.get("token");
    if (token == null || System.currentTimeMillis() > loginExpiresAtMillis) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Invalid or expired login token\"}");
      return;
    }
    byte[] provided = token.getBytes(StandardCharsets.US_ASCII);
    boolean matches =
        provided.length == loginTokenBytes.length
            && MessageDigest.isEqual(loginTokenBytes, provided);
    if (!matches || !loginConsumed.compareAndSet(false, true)) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Invalid or already used login token\"}");
      return;
    }
    SecureRandom rng = new SecureRandom();
    byte[] rawBearer = new byte[24];
    rng.nextBytes(rawBearer);
    String bearer = hex(rawBearer);
    synchronized (sseLock) {
      if (closed.get()) return;
      disconnectedSince = System.nanoTime();
      sessionBearerBytes = bearer.getBytes(StandardCharsets.US_ASCII);
    }
    sendJson(
        ex,
        200,
        "{\"bearer\":\"" + bearer + "\",\"maxVts\":" + MAX_VTS_PER_SESSION
            + ",\"warning\":\"Web shell has terminal-root privileges; explicit shutdown stops the entire JVM.\"}");
  }

  private void handleEvents(HttpExchange ex) throws IOException {
    applySecurityHeaders(ex.getResponseHeaders());
    if (!"GET".equals(ex.getRequestMethod())) {
      sendJson(ex, 405, "{\"error\":\"METHOD_NOT_ALLOWED\"}");
      return;
    }
    if (!checkHostAndOrigin(ex, false) || !checkBearer(ex)) return;

    Map<Long, Long> cursors = parseCursors(ex.getRequestURI().getQuery());
    SseWriter writer = new SseWriter();
    synchronized (sseLock) {
      if (!closed.get() && !sessionRevoked) {
        if (activeWriter != null) activeWriter.thread.interrupt();
        activeWriter = writer;
        disconnectedSince = 0;
      }
    }
    if (activeWriter != writer) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\"}");
      return;
    }
    Headers headers = ex.getResponseHeaders();
    headers.set("Content-Type", "text/event-stream; charset=utf-8");
    try {
      writer.writingSince = System.nanoTime();
      ex.sendResponseHeaders(200, 0);
      OutputStream out = ex.getResponseBody();
      writeFrame(writer, out, ": connected\n\n");
      long lastHeartbeat = System.nanoTime();
      while (activeWriter == writer && !writer.thread.isInterrupted()) {
        List<WebTerminalSession> snapshot = new ArrayList<>(sessions.values());
        snapshot.sort(Comparator.comparingLong(WebTerminalSession::vtId));
        cursors.keySet().retainAll(sessions.keySet());
        boolean sentAny = false;
        for (WebTerminalSession vt : snapshot) {
          if (activeWriter != writer || writer.thread.isInterrupted()) break;
          var ev = vt.pollNextEvent(cursors.getOrDefault(vt.vtId(), 0L));
          if (ev != null) {
            writeFrame(writer, out, "data: " + ev.toJson() + "\n\n");
            cursors.put(vt.vtId(), ev.sequence());
            sentAny = true;
          }
        }
        if (sentAny) continue;
        long now = System.nanoTime();
        if (now - lastHeartbeat >= TimeUnit.SECONDS.toNanos(HEARTBEAT_SECONDS)) {
          writeFrame(writer, out, ": ping\n\n");
          lastHeartbeat = now;
        }
        synchronized (sseLock) {
          if (!outputSignal && activeWriter == writer) sseLock.wait(500L);
          outputSignal = false;
        }
      }
    } catch (IOException disconnected) {
      // Client disconnected or the watchdog interrupted a stalled socket write.
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
    } finally {
      synchronized (sseLock) {
        if (activeWriter == writer) {
          activeWriter = null;
          disconnectedSince = System.nanoTime();
        }
      }
      ex.close();
    }
  }

  private static void writeFrame(SseWriter writer, OutputStream out, String frame) throws IOException {
    writer.writingSince = System.nanoTime();
    out.write(frame.getBytes(StandardCharsets.UTF_8));
    out.flush();
    writer.writingSince = 0;
  }

  private void handleVt(HttpExchange ex) throws IOException {
    applySecurityHeaders(ex.getResponseHeaders());
    String method = ex.getRequestMethod();
    boolean requireOrigin = !"GET".equals(method);
    if (!checkHostAndOrigin(ex, requireOrigin) || !checkBearer(ex)) return;

    String path = ex.getRequestURI().getPath();
    if ("/api/vt".equals(path)) {
      if ("GET".equals(method)) {
        handleListVts(ex);
      } else if ("POST".equals(method)) {
        handleCreateVt(ex);
      } else {
        sendJson(ex, 405, "{\"error\":\"METHOD_NOT_ALLOWED\"}");
      }
      return;
    }

    if (!path.startsWith("/api/vt/")) {
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }
    String rest = path.substring("/api/vt/".length());
    String[] parts = rest.split("/", -1);
    long vtId;
    try {
      vtId = Long.parseLong(parts[0]);
    } catch (NumberFormatException bad) {
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }
    WebTerminalSession vt = sessions.get(vtId);
    if (vt == null) {
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }

    if (parts.length == 1 && "DELETE".equals(method)) {
      handleDeleteVt(ex, vt);
      return;
    }
    if (parts.length == 2 && "POST".equals(method)) {
      switch (parts[1]) {
        case "input" -> handleInputVt(ex, vt);
        case "interrupt" -> handleInterruptVt(ex, vt);
        case "resize" -> handleResizeVt(ex, vt);
        case "decision" -> handleDecisionVt(ex, vt);
        default -> sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      }
      return;
    }
    sendJson(ex, 405, "{\"error\":\"METHOD_NOT_ALLOWED\"}");
  }

  private void handleListVts(HttpExchange ex) throws IOException {
    List<WebTerminalSession> list = new ArrayList<>(sessions.values());
    list.sort(Comparator.comparingLong(WebTerminalSession::vtId));
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < list.size(); i++) {
      WebTerminalSession vt = list.get(i);
      if (i > 0) sb.append(',');
      sb.append("{\"vtId\":").append(vt.vtId())
          .append(",\"label\":\"").append(vt.label())
          .append("\",\"state\":\"").append(vt.state().name())
          .append("\"}");
    }
    sb.append(']');
    sendJson(ex, 200, sb.toString());
  }

  private void handleCreateVt(HttpExchange ex) throws IOException {
    if (closed.get() || sessionRevoked) {
      sendJson(ex, 403, "{\"error\":\"FORBIDDEN\"}");
      return;
    }
    byte[] body = readBoundedBody(ex, 4096);
    if (body == null) {
      sendJson(ex, 413, "{\"error\":\"PAYLOAD_TOO_LARGE\"}");
      return;
    }
    Map<String, Integer> ints = parseJsonInts(new String(body, StandardCharsets.UTF_8));
    int cols = ints.getOrDefault("columns", 80);
    int rows = ints.getOrDefault("rows", 24);
    if (cols <= 0 || cols > 500 || rows <= 0 || rows > 200) {
      sendJson(ex, 400, "{\"error\":\"CONFIG_ERROR\",\"message\":\"Invalid terminal dimensions\"}");
      return;
    }

    long vtId;
    WebTerminalSession session;
    synchronized (sessions) {
      long aliveCount = sessions.values().stream()
          .filter(s -> s.state() != WebTerminalSession.State.CLOSED)
          .count();
      if (aliveCount >= MAX_VTS_PER_SESSION) {
        sendJson(ex, 429, "{\"error\":\"RATE_LIMIT\",\"message\":\"Maximum Web VT count reached\"}");
        return;
      }
      vtId = nextVtId.getAndIncrement();
      session = new WebTerminalSession(vtId, "tty" + vtId, kernel.terminals(), this::notifyOutput);
      sessions.put(vtId, session);
    }

    try {
      LaunchRequest shellReq = new LaunchRequest(
          "host",
          List.of("tbox:tsh"),
          initRequest.cwd(),
          initRequest.environment(),
          initRequest.classpath());
      // Construct the editor before allocating a shell PID or registering a VT.
      WebLineEditor editor;
      try {
        editor = session.prepareLineEditor(cols, rows);
      } catch (IOException | LinkageError editorFailure) {
        throw new KernelException(ErrorCode.START_FAILED, "Line editor init failed", editorFailure);
      }
      JVK.TerminalExecution created = kernel.startTerminal(
          1L, shellReq, pid -> kernel.terminals().attach(
              pid, false, new VirtualTerminalService.Size(cols, rows), session.out(),
              session.err(), WebTerminalSession.INPUT_CAPACITY_BYTES, editor));
      session.attach(created.terminal(), created.execution().process().pid());
      sessionsByTerminalId.put(created.terminal().id(), session);
      created.execution().cleanupCompletion().whenComplete(
          (ignored, failure) -> {
            sessionsByTerminalId.remove(created.terminal().id(), session);
            finishSession(session, true, failure);
          });
      if (closed.get() || sessionRevoked) {
        loseFrontend(session);
        sendJson(ex, 403, "{\"error\":\"FORBIDDEN\",\"message\":\"Web console closing\"}");
        return;
      }
      sendJson(
          ex,
          201,
          "{\"vtId\":" + vtId + ",\"label\":\"" + session.label() + "\",\"state\":\"RUNNING\"}");
    } catch (RuntimeException failure) {
      session.finish(false, failure);
      sessions.remove(vtId, session);
      String msg = failure.getMessage() == null ? "Terminal start failed" : failure.getMessage();
      sendJson(ex, 500, "{\"error\":\"START_FAILED\",\"message\":\"" + escapeJson(msg) + "\"}");
    }
  }

  private void handleInputVt(HttpExchange ex, WebTerminalSession vt) throws IOException {
    byte[] body = readBoundedBody(ex, WebTerminalSession.MAX_INPUT_BYTES);
    if (body == null) {
      sendJson(ex, 413, "{\"error\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Input exceeds 32 KiB limit\"}");
      return;
    }
    try {
      boolean accepted = vt.enqueueInput(body);
      if (!accepted) {
        sendJson(ex, 429, "{\"error\":\"RATE_LIMIT\",\"message\":\"Terminal input queue full\"}");
        return;
      }
      sendJson(ex, 200, "{\"ok\":true}");
    } catch (KernelException gone) {
      sendJson(ex, 409, "{\"error\":\"RESOURCE_CLOSED\"}");
    }
  }

  private void handleInterruptVt(HttpExchange ex, WebTerminalSession vt) throws IOException {
    long fid = vt.frontendId();
    if (fid < 0 || vt.state() != WebTerminalSession.State.RUNNING) {
      sendJson(ex, 409, "{\"error\":\"RESOURCE_CLOSED\"}");
      return;
    }
    try {
      kernel.terminals().interrupt(fid);
      sendJson(ex, 200, "{\"ok\":true}");
    } catch (KernelException gone) {
      sendJson(ex, 409, "{\"error\":\"" + gone.code().name() + "\"}");
    }
  }

  private void handleResizeVt(HttpExchange ex, WebTerminalSession vt) throws IOException {
    byte[] body = readBoundedBody(ex, 1024);
    if (body == null) {
      sendJson(ex, 413, "{\"error\":\"PAYLOAD_TOO_LARGE\"}");
      return;
    }
    Map<String, Integer> ints = parseJsonInts(new String(body, StandardCharsets.UTF_8));
    Integer cols = ints.get("columns");
    Integer rows = ints.get("rows");
    if (cols == null || rows == null || cols <= 0 || cols > 500 || rows <= 0 || rows > 200) {
      sendJson(ex, 400, "{\"error\":\"CONFIG_ERROR\",\"message\":\"Positive columns and rows required\"}");
      return;
    }
    long fid = vt.frontendId();
    if (fid < 0 || vt.state() != WebTerminalSession.State.RUNNING) {
      sendJson(ex, 409, "{\"error\":\"RESOURCE_CLOSED\"}");
      return;
    }
    try {
      kernel.terminals().resize(fid, new VirtualTerminalService.Size(cols, rows));
      vt.resizeLineEditor(cols, rows);
      sendJson(ex, 200, "{\"ok\":true}");
    } catch (KernelException gone) {
      sendJson(ex, 409, "{\"error\":\"" + gone.code().name() + "\"}");
    }
  }

  private void handleDeleteVt(HttpExchange ex, WebTerminalSession vt) throws IOException {
    try {
      var intent = vt.requestClose();
      if (intent == null) {
        var state = vt.state();
        int status = switch (state) {
          case CLOSED -> 200;
          case CLOSING -> 202;
          default -> 409;
        };
        sendJson(ex, status, "{\"status\":\"" + state + "\"}");
      } else if (intent.result() == VirtualTerminalService.CloseResult.STOP_FOREGROUND) {
        httpExecutor.execute(() -> {
          try {
            kernel.closeFrontend(intent);
          } catch (RuntimeException failure) {
            finishSession(vt, false, failure);
            return;
          }
          finishSession(vt, false, null);
        });
        sendJson(ex, 202, "{\"status\":\"CLOSING\"}");
      } else {
        sendJson(ex, 200, "{\"status\":\"CONFIRM_LAST\",\"token\":" + intent.token() + "}");
      }
    } catch (KernelException gone) {
      sendJson(ex, 409, "{\"error\":\"" + gone.code().name() + "\"}");
    }
  }

  private void handleDecisionVt(HttpExchange ex, WebTerminalSession vt) throws IOException {
    byte[] body = readBoundedBody(ex, 1024);
    if (body == null) {
      sendJson(ex, 413, "{\"error\":\"PAYLOAD_TOO_LARGE\"}");
      return;
    }
    String raw = new String(body, StandardCharsets.UTF_8);
    Map<String, String> strs = parseJsonStrings(raw);
    Map<String, Integer> ints = parseJsonInts(raw);
    String decisionStr = strs.get("decision");
    Integer token = ints.get("token");
    if (token == null) {
      sendJson(ex, 409, "{\"error\":\"INVALID_STATE\",\"message\":\"No matching close intent\"}");
      return;
    }
    VirtualTerminalService.Decision decision;
    if ("SHUTDOWN".equals(decisionStr)) {
      decision = VirtualTerminalService.Decision.SHUTDOWN;
    } else if ("CONTINUE".equals(decisionStr)) {
      decision = VirtualTerminalService.Decision.CONTINUE;
    } else {
      sendJson(ex, 400, "{\"error\":\"CONFIG_ERROR\",\"message\":\"decision must be SHUTDOWN or CONTINUE\"}");
      return;
    }
    try {
      vt.decide(token, decision);
    } catch (KernelException gone) {
      sendJson(ex, 409, "{\"error\":\"" + gone.code().name() + "\"}");
      return;
    }
    sendJson(ex, 200, "{\"status\":\"" + decision.name() + "\"}");
  }

  private void finishSession(WebTerminalSession vt, boolean fromShell, Throwable failure) {
    if (!vt.finish(fromShell, failure)) return;
    if (failure != null) {
      diagnostics.println("Web VT " + vt.vtId() + " PID " + vt.rootPid()
          + " CLEANUP_FAILED: " + failure);
    } else {
      pruneHistory();
    }
  }

  // Keep a short replay window for lost final frames. Failed cleanups retain
  // their slot and diagnostic until shutdown rather than freeing a live VT.
  private void pruneHistory() {
    synchronized (sessions) {
      var history = sessions.values().stream()
          .filter(vt -> vt.state() == WebTerminalSession.State.CLOSED)
          .sorted(Comparator.comparingLong(WebTerminalSession::closedAtNanos).reversed())
          .toList();
      long now = System.nanoTime();
      for (int i = 0; i < history.size(); i++) {
        var vt = history.get(i);
        if (i >= MAX_VTS_PER_SESSION
            || now - vt.closedAtNanos() >= TimeUnit.SECONDS.toNanos(DISCONNECT_GRACE_SECONDS)) {
          sessions.remove(vt.vtId(), vt);
        }
      }
    }
  }

  private void checkDeadlines() {
    pruneHistory();
    synchronized (sseLock) {
      if (closed.get() || sessionRevoked) return;
      long now = System.nanoTime();
      if (activeWriter != null) {
        long since = activeWriter.writingSince;
        if (since != 0 && now - since >= TimeUnit.SECONDS.toNanos(WRITE_TIMEOUT_SECONDS)) {
          // The JDK HTTP server writes through an interruptible SocketChannel.
          activeWriter.thread.interrupt();
          activeWriter = null;
          disconnectedSince = now;
        }
        return;
      }
      if (disconnectedSince == 0 ||
          now - disconnectedSince < TimeUnit.SECONDS.toNanos(DISCONNECT_GRACE_SECONDS)) return;
      sessionRevoked = true;
      sessionBearerBytes = null;
    }
    kernel.setEditorOpener(null);
    sessionsByTerminalId.clear();
    sessions.values().forEach(this::loseFrontend);
  }

  private void loseFrontend(WebTerminalSession vt) {
    if (!vt.markLostOnce()) return;
    try {
      kernel.frontendLost(vt.frontendId());
    } catch (RuntimeException failure) {
      diagnostics.println("Web VT " + vt.vtId() + " frontend loss failed: " + failure);
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    synchronized (sseLock) {
      sessionRevoked = true;
      sessionBearerBytes = null;
      if (activeWriter != null) {
        activeWriter.thread.interrupt();
        activeWriter = null;
      }
    }
    server.stop(0);
    timer.shutdownNow();
    kernel.setEditorOpener(null);
    sessionsByTerminalId.clear();
    sessions.values().forEach(this::loseFrontend);
    httpExecutor.shutdown();
  }

  private static byte[] readBoundedBody(HttpExchange ex, int maxBytes) throws IOException {
    try (InputStream in = ex.getRequestBody()) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int total = 0;
      int n;
      while ((n = in.read(buf)) >= 0) {
        total += n;
        if (total > maxBytes) {
          return null;
        }
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    }
  }

  private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static Map<Long, Long> parseCursors(String rawQuery) {
    Map<Long, Long> map = new HashMap<>();
    if (rawQuery == null || rawQuery.isEmpty()) return map;
    for (String pair : rawQuery.split("&")) {
      if (!pair.startsWith("cursors=")) continue;
      String val = pair.substring("cursors=".length());
      for (String entry : val.split(",")) {
        int colon = entry.indexOf(':');
        if (colon <= 0) continue;
        try {
          long id = Long.parseLong(entry.substring(0, colon));
          long seq = Long.parseLong(entry.substring(colon + 1));
          if (id > 0 && seq >= 0) map.put(id, seq);
        } catch (NumberFormatException ignored) {
        }
      }
    }
    return map;
  }

  private static Map<String, String> parseJsonStrings(String json) {
    Map<String, String> map = new LinkedHashMap<>();
    Matcher m = JSON_STR_PATTERN.matcher(json);
    while (m.find()) {
      map.put(m.group(1), unescapeJson(m.group(2)));
    }
    return map;
  }

  private static Map<String, Integer> parseJsonInts(String json) {
    Map<String, Integer> map = new LinkedHashMap<>();
    Matcher m = JSON_INT_PATTERN.matcher(json);
    while (m.find()) {
      try {
        map.put(m.group(1), Integer.parseInt(m.group(2)));
      } catch (NumberFormatException ignored) {
      }
    }
    return map;
  }

  private static String unescapeJson(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\\' && i + 1 < s.length()) {
        char next = s.charAt(++i);
        switch (next) {
          case '"' -> sb.append('"');
          case '\\' -> sb.append('\\');
          case '/' -> sb.append('/');
          case 'n' -> sb.append('\n');
          case 'r' -> sb.append('\r');
          case 't' -> sb.append('\t');
          default -> sb.append(next);
        }
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  private static String escapeJson(String s) {
    return s.replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r");
  }

  private static String hex(byte[] bytes) {
    char[] digits = "0123456789abcdef".toCharArray();
    char[] out = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      int v = bytes[i] & 0xff;
      out[i * 2] = digits[v >>> 4];
      out[i * 2 + 1] = digits[v & 0x0f];
    }
    return new String(out);
  }

  private void handleAceAsset(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath();
    String prefix = "/vendor/ace/";
    if (!path.startsWith(prefix)) {
      applySecurityHeaders(ex.getResponseHeaders());
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }
    String name = path.substring(prefix.length());
    byte[] data = aceAssets.get(name);
    if (data == null || !ACE_ALLOWED_FILES.contains(name)) {
      applySecurityHeaders(ex.getResponseHeaders());
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }
    serveStatic(ex, "application/javascript; charset=utf-8", data);
  }

  private void handleFile(HttpExchange ex) throws IOException {
    applySecurityHeaders(ex.getResponseHeaders());
    if (!"/api/file".equals(ex.getRequestURI().getPath())) {
      sendJson(ex, 404, "{\"error\":\"NOT_FOUND\"}");
      return;
    }
    String method = ex.getRequestMethod();
    if ("GET".equals(method)) {
      if (!checkHostAndOrigin(ex, false) || !checkBearer(ex)) return;
      String rawPath;
      try {
        rawPath = parseSinglePathQuery(ex.getRequestURI().getRawQuery());
      } catch (WebFileService.FileApiException badQuery) {
        sendFileError(ex, badQuery);
        return;
      }
      try {
        WebFileService.FileView view = fileService.readFile(rawPath);
        String json =
            "{\"path\":\"" + WebFileService.escapeJsonFull(view.path())
                + "\",\"content\":\"" + WebFileService.escapeJsonFull(view.content())
                + "\",\"mtimeMillis\":" + view.mtimeMillis()
                + ",\"sha256\":\"" + view.sha256()
                + "\",\"readonly\":" + view.readonly()
                + ",\"bom\":" + view.bom()
                + ",\"eol\":\"" + view.eol().name() + "\"}";
        sendJson(ex, 200, json);
      } catch (WebFileService.FileApiException api) {
        sendFileError(ex, api);
      }
    } else if ("PUT".equals(method)) {
      if (!checkHostAndOrigin(ex, true) || !checkBearer(ex)) return;
      if (!isJsonContentType(ex.getRequestHeaders().getFirst("Content-Type"))) {
        sendJson(
            ex,
            415,
            "{\"error\":\"UNSUPPORTED_MEDIA_TYPE\",\"message\":\"Content-Type must be application/json\"}");
        return;
      }
      byte[] body = readBoundedBody(ex, WebFileService.MAX_PUT_BODY_BYTES);
      if (body == null) {
        sendJson(
            ex,
            413,
            "{\"error\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Request exceeds 7 MiB limit\"}");
        return;
      }
      try {
        WebFileService.PutRequest req = WebFileService.parsePutRequest(body);
        WebFileService.FileSaved saved = fileService.writeFile(req);
        String json =
            "{\"path\":\"" + WebFileService.escapeJsonFull(saved.path())
                + "\",\"mtimeMillis\":" + saved.mtimeMillis()
                + ",\"sha256\":\"" + saved.sha256()
                + "\",\"bom\":" + saved.bom()
                + ",\"eol\":\"" + saved.eol().name() + "\"}";
        sendJson(ex, saved.created() ? 201 : 200, json);
      } catch (WebFileService.FileApiException api) {
        sendFileError(ex, api);
      }
    } else {
      sendJson(ex, 405, "{\"error\":\"METHOD_NOT_ALLOWED\"}");
    }
  }

  private static boolean isJsonContentType(String contentType) {
    if (contentType == null) return false;
    String[] parts = contentType.split(";", -1);
    String mediaType = parts[0].trim().toLowerCase(java.util.Locale.ROOT);
    if (!"application/json".equals(mediaType)) return false;
    for (int i = 1; i < parts.length; i++) {
      String param = parts[i].trim();
      if (param.isEmpty()) continue;
      int eq = param.indexOf('=');
      if (eq <= 0) return false;
      String name = param.substring(0, eq).trim().toLowerCase(java.util.Locale.ROOT);
      String value = param.substring(eq + 1).trim();
      if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
        value = value.substring(1, value.length() - 1);
      }
      if ("charset".equals(name) && !"utf-8".equalsIgnoreCase(value)) {
        return false;
      }
    }
    return true;
  }

  private void sendFileError(HttpExchange ex, WebFileService.FileApiException api)
      throws IOException {
    StringBuilder sb = new StringBuilder(128);
    sb.append("{\"error\":\"").append(WebFileService.escapeJsonFull(api.code()))
        .append("\",\"message\":\"").append(WebFileService.escapeJsonFull(api.getMessage()))
        .append("\"");
    if (api.status() == 404 && api.createPath() != null) {
      sb.append(",\"canCreate\":true,\"path\":\"")
          .append(WebFileService.escapeJsonFull(api.createPath())).append('"');
    }
    sb.append('}');
    sendJson(ex, api.status(), sb.toString());
  }

  private static String parseSinglePathQuery(String rawQuery) {
    if (rawQuery == null || rawQuery.isEmpty()) {
      throw new WebFileService.FileApiException(400, "INVALID_PATH", "path query parameter required");
    }
    String found = null;
    for (String pair : rawQuery.split("&", -1)) {
      if (pair.isEmpty()) {
        throw new WebFileService.FileApiException(400, "INVALID_PATH", "Empty query parameter");
      }
      int eq = pair.indexOf('=');
      if (eq <= 0) {
        throw new WebFileService.FileApiException(400, "INVALID_PATH", "Malformed query parameter");
      }
      String key = decodeStrictQueryComponent(pair.substring(0, eq));
      if (!"path".equals(key)) {
        throw new WebFileService.FileApiException(400, "INVALID_PATH", "Unsupported query parameter");
      }
      if (found != null) {
        throw new WebFileService.FileApiException(400, "INVALID_PATH", "Duplicate path parameter");
      }
      found = decodeStrictQueryComponent(pair.substring(eq + 1));
    }
    if (found == null || found.isEmpty()) {
      throw new WebFileService.FileApiException(400, "INVALID_PATH", "path query parameter required");
    }
    return found;
  }

  private static String decodeStrictQueryComponent(String encoded) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(encoded.length());
    for (int i = 0; i < encoded.length(); i++) {
      char c = encoded.charAt(i);
      if (c == '+') {
        bytes.write(' ');
      } else if (c == '%') {
        if (i + 2 >= encoded.length()) {
          throw new WebFileService.FileApiException(400, "INVALID_PATH", "Incomplete percent-escape");
        }
        int hi = Character.digit(encoded.charAt(i + 1), 16);
        int lo = Character.digit(encoded.charAt(i + 2), 16);
        if (hi < 0 || lo < 0) {
          throw new WebFileService.FileApiException(400, "INVALID_PATH", "Invalid percent-escape");
        }
        bytes.write((hi << 4) | lo);
        i += 2;
      } else if (c < 0x80) {
        bytes.write(c);
      } else {
        throw new WebFileService.FileApiException(400, "INVALID_PATH", "Non-ASCII query character");
      }
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes.toByteArray()))
          .toString();
    } catch (CharacterCodingException badUtf8) {
      throw new WebFileService.FileApiException(400, "INVALID_PATH", "Invalid UTF-8 in query");
    }
  }

  private static Map<String, byte[]> loadAceAssets(Path aceDir) throws IOException {
    Map<String, byte[]> map = new HashMap<>();
    if (!Files.isDirectory(aceDir)) {
      return map;
    }
    for (String name : ACE_ALLOWED_FILES) {
      Path file = aceDir.resolve(name);
      if (Files.isRegularFile(file)) {
        map.put(name, Files.readAllBytes(file));
      }
    }
    return map;
  }

  private static boolean isJlineAvailable() {
    try {
      Class.forName("org.jline.terminal.impl.LineDisciplineTerminal", false, WebConsole.class.getClassLoader());
      Class.forName("org.jline.reader.LineReaderBuilder", false, WebConsole.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException | LinkageError missing) {
      return false;
    }
  }

  private static Path resolveShareWeb(Path artifact) {
    if (artifact == null) return null;
    Path dir = artifact.toAbsolutePath().normalize().getParent();
    if (dir == null) return null;
    Path webDir = dir.resolve("share").resolve("web");
    if (Files.isRegularFile(webDir.resolve("xterm.js"))
        && Files.isRegularFile(webDir.resolve("xterm.css"))
        && Files.isRegularFile(webDir.resolve("addon-fit.js"))) {
      return webDir;
    }
    return null;
  }

  private static byte[] loadResource(String path) throws IOException {
    try (InputStream in = WebConsole.class.getClassLoader().getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Missing web console resource: " + path);
      }
      return in.readAllBytes();
    }
  }
}
