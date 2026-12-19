import {
  readBootResource,
  initialCwd,
  initialEnv,
  bootClasspath,
  initArgs,
  createTerminal,
  runOneShotScript,
  awaitShutdown,
} from "jvk:init";

function validateInittab(text) {
  if (text == null) return;
  const lines = text.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const trimmed = lines[i].trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    if (!/^[A-Za-z_][A-Za-z0-9_.-]*\s*=\s*.*$/.test(trimmed)) {
      throw new Error(`CONFIG_ERROR: META-INF/etc/inittab:${i + 1}: Invalid init directive`);
    }
  }
}

const inittab = readBootResource("/etc/inittab");
validateInittab(inittab);

const envObj = initialEnv();
const envKeys = Object.keys(envObj);
const envValues = envKeys.map((k) => String(envObj[k]));
const cp = Array.from(bootClasspath());
const oneShotArgs = Array.from(initArgs());

if (oneShotArgs.length > 0) {
  runOneShotScript({
    runtimeId: "host",
    argv: ["tbox:script", ...oneShotArgs],
    cwd: initialCwd(),
    environmentKeys: envKeys,
    environmentValues: envValues,
    classpath: cp,
    stdoutPath: null,
    stdoutAppend: false,
    stderrPath: null,
    stderrAppend: false,
  });
} else {
  createTerminal({
    runtimeId: "host",
    argv: ["tbox:tsh"],
    cwd: initialCwd(),
    environmentKeys: envKeys,
    environmentValues: envValues,
    classpath: cp,
    stdoutPath: null,
    stdoutAppend: false,
    stderrPath: null,
    stderrAppend: false,
  });

  awaitShutdown();
}
