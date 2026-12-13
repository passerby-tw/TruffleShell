package org.espressh.runtime.nodelibs;

import java.util.Map;
import org.graalvm.polyglot.proxy.ProxyObject;

/**
 * Host-side plugin contract for modular NodeLibs ({@code libnode}, {@code libnodecore}, and future
 * {@code libnodeio} / {@code libnodenet}). Every library declares its virtual {@code node:*} ES
 * modules, optional closed-over Host primitives (Invariant I-12), and deterministic cleanup.
 */
public interface NodeLib extends AutoCloseable {
  String id();

  /** Virtual module specifier (e.g. {@code node:path}) to ES module source text. */
  Map<String, String> modules();

  /**
   * Optional Host primitives bound via closure injection for this library. Return {@code null} for
   * pure-JS libraries such as {@code libnode}.
   */
  default ProxyObject bridge(NodeHostLoop loop) {
    return null;
  }

  @Override
  default void close() {}
}
