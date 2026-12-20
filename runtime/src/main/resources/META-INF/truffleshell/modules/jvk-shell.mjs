import { __get } from "jvk:_bootstrap";

const bridge = __get();

export const spawn = (spec) => bridge.spawn(spec);
export const startPipeline = (spec) => bridge.startPipeline(spec);
export const waitOutcome = (pid) => bridge.waitOutcome(pid);
export const processList = () => bridge.processList();
export const kill = (pid) => bridge.kill(pid);
export const runtimeList = () => bridge.runtimeList();
export const terminalState = () => bridge.terminalState();
export const tryCloseTerminal = () => bridge.tryCloseTerminal();
export const requestShutdown = () => bridge.requestShutdown();

export const readLine = (prompt = "") => bridge.readLine(String(prompt));
export const openEditor = (filePath) => bridge.openEditor(String(filePath));
export const writeOut = (text) => bridge.writeOut(String(text));
export const writeErr = (text) => bridge.writeErr(String(text));

export const initialCwd = () => bridge.initialCwd();
export const initialEnv = () => bridge.initialEnv();
export const bootClasspath = () => bridge.bootClasspath();
export const runtimeId = () => bridge.runtimeId();
export const coreutilsPath = () => {
  const value = bridge.coreutilsPath();
  return value == null ? null : String(value);
};
export const resolveDirectory = (cwd, target) => bridge.resolveDirectory(cwd, target);
export const resolvePath = (cwd, target) => bridge.resolvePath(cwd, target);
export const resolveShebang = (cwd, target) => bridge.resolveShebang(cwd, target);
