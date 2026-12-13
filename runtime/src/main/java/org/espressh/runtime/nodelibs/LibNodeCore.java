package org.espressh.runtime.nodelibs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

/**
 * Core NodeLibs scheduling and process bridge ({@code libnodecore}). Adapts {@code node:timers}
 * and {@code node:process} onto a JVP-owned {@link NodeHostLoop} without leaking Host objects.
 */
public final class LibNodeCore implements NodeLib {
  private static final String NODE_TIMERS =
      LibNode.load("META-INF/truffleshell/modules/node-timers.mjs");
  private static final String NODE_PROCESS =
      LibNode.load("META-INF/truffleshell/modules/node-process.mjs");

  private static final Map<String, String> MODULES =
      Map.of(
          "node:timers", NODE_TIMERS,
          "node:process", NODE_PROCESS);

  private final List<String> argv;

  public LibNodeCore(List<String> argv) {
    this.argv = List.copyOf(Objects.requireNonNull(argv));
  }

  @Override
  public String id() {
    return "libnodecore";
  }

  @Override
  public Map<String, String> modules() {
    return MODULES;
  }

  @Override
  public ProxyObject bridge(NodeHostLoop loop) {
    Objects.requireNonNull(loop);
    Map<String, Object> members =
        Map.ofEntries(
            Map.entry("argv", (ProxyExecutable) a -> ProxyArray.fromList(List.copyOf(argv))),
            Map.entry("cwd", (ProxyExecutable) a -> loop.cwd().toString()),
            Map.entry("env", (ProxyExecutable) a -> ProxyObject.fromMap(Map.copyOf(loop.env()))),
            Map.entry(
                "writeOut",
                (ProxyExecutable)
                    a -> {
                      write(loop.io().out(), a.length > 0 ? a[0].asString() : "");
                      return true;
                    }),
            Map.entry(
                "writeErr",
                (ProxyExecutable)
                    a -> {
                      write(loop.io().err(), a.length > 0 ? a[0].asString() : "");
                      return true;
                    }),
            Map.entry(
                "exit",
                (ProxyExecutable)
                    a -> {
                      int code = a.length > 0 && a[0].fitsInInt() ? a[0].asInt() : 0;
                      loop.requestExit(code);
                      return null;
                    }),
            Map.entry(
                "scheduleTimer",
                (ProxyExecutable)
                    a -> {
                      long delayMs = a[0].asLong();
                      boolean repeat = a[1].asBoolean();
                      Value callback = a[2];
                      return loop.scheduleTimer(delayMs, repeat, callback::executeVoid);
                    }),
            Map.entry(
                "clearTimer",
                (ProxyExecutable)
                    a -> {
                      if (a.length > 0 && a[0].fitsInLong()) {
                        loop.clearTimer(a[0].asLong());
                      }
                      return null;
                    }),
            Map.entry(
                "startStdin",
                (ProxyExecutable)
                    a -> {
                      Value onData = a[0];
                      Value onEnd = a[1];
                      loop.startStdin(chunk -> onData.executeVoid(chunk), onEnd::executeVoid);
                      return null;
                    }),
            Map.entry(
                "pauseStdin",
                (ProxyExecutable)
                    a -> {
                      loop.pauseStdin();
                      return null;
                    }));
    return ProxyObject.fromMap(members);
  }

  private static void write(java.io.OutputStream out, String text) {
    try {
      out.write(text.getBytes(StandardCharsets.UTF_8));
      out.flush();
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }
}
