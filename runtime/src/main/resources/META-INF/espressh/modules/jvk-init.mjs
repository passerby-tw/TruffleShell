const bridge = globalThis.__jvk_bootstrap_once();

export const readBootResource = (logicalName) => bridge.readBootResource(logicalName);
export const initialCwd = () => bridge.initialCwd();
export const initialEnv = () => bridge.initialEnv();
export const bootClasspath = () => bridge.bootClasspath();
export const createTerminal = (spec) => bridge.createTerminal(spec);
export const awaitShutdown = () => bridge.awaitShutdown();
