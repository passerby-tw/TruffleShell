package org.espressh.runtime.nodelibs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Pure ECMAScript standard library layer ({@code libnode}). Zero Host Java primitives, zero I/O,
 * zero Event Loop; safely shareable across lightweight {@code jvk-js} and full {@code jvk-node}.
 */
public final class LibNode implements NodeLib {
  private static final String NODE_PATH = load("META-INF/truffleshell/modules/node-path.mjs");
  private static final String NODE_EVENTS = load("META-INF/truffleshell/modules/node-events.mjs");
  private static final String NODE_UTIL = load("META-INF/truffleshell/modules/node-util.mjs");

  private static final Map<String, String> MODULES =
      Map.of(
          "node:path", NODE_PATH,
          "node:events", NODE_EVENTS,
          "node:util", NODE_UTIL);

  @Override
  public String id() {
    return "libnode";
  }

  @Override
  public Map<String, String> modules() {
    return MODULES;
  }

  public static String pathSource() {
    return NODE_PATH;
  }

  static String load(String resource) {
    try (InputStream in = LibNode.class.getClassLoader().getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("Missing embedded NodeLib resource: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new UncheckedIOException("Cannot read embedded NodeLib resource: " + resource, failure);
    }
  }
}
