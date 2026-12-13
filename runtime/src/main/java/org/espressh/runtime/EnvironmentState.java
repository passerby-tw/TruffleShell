package org.espressh.runtime;

import java.util.Map;

/** Host-owned per-Context environment snapshot. No Guest receiver or Espresso dependency. */
public final class EnvironmentState {
  private volatile Map<String, String> snapshot;

  public EnvironmentState(Map<String, String> env) {
    replace(env);
  }

  public void replace(Map<String, String> env) {
    snapshot = Map.copyOf(env);
  }

  public Map<String, String> snapshot() {
    return snapshot;
  }
}
