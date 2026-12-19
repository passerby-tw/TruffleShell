import { __get } from "jvk:_bootstrap";

const bridge = __get();

export const readBootResource = (logicalName) => bridge.readBootResource(logicalName);
export const initialCwd = () => bridge.initialCwd();
export const initialEnv = () => bridge.initialEnv();
export const bootClasspath = () => bridge.bootClasspath();
export const initArgs = () => bridge.initArgs();
export const createTerminal = (spec) => bridge.createTerminal(spec);
export const runOneShotScript = (spec) => bridge.runOneShotScript(spec);
export const awaitShutdown = () => bridge.awaitShutdown();
