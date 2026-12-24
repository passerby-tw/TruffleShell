package org.espressh.runtime;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarFile;
import org.espressh.core.*;

/** Host boot and assembly for the packaged shell or an explicit managed init. */
public final class HostLauncher {
    private HostLauncher() {}
    public record Prepared(
        BootPlan boot, Path hostJavaHome, String entryClass, boolean oneShot, Integer webPort) {
        public Prepared(BootPlan boot, Path hostJavaHome, String entryClass) {
            this(boot, hostJavaHome, entryClass, false, null);
        }

        public Prepared(BootPlan boot, Path hostJavaHome, String entryClass, boolean oneShot) {
            this(boot, hostJavaHome, entryClass, oneShot, null);
        }
    }
    public static Prepared prepare(Path runningArtifact,List<String> argv,Path cwd,Map<String,String> env) throws IOException {
        boolean packaged=false;
        if(Files.isRegularFile(runningArtifact))try(var jar=new JarFile(runningArtifact.toFile())) {
            packaged=jar.getJarEntry(JavaScriptRuntime.INIT_RESOURCE)!=null
                    && jar.getJarEntry(JavaScriptRuntime.SHELL_RESOURCE)!=null
                    && jar.getJarEntry(JavaScriptRuntime.TBOX_RESOURCE)!=null;
        }
        boolean oneShot = false;
        Integer webPort = null;
        List<String> effectiveArgv = argv;
        if (packaged && (argv.isEmpty() || !argv.get(0).equals("--boot"))) {
            var parsedWeb = extractWebOption(argv);
            webPort = parsedWeb.webPort();
            effectiveArgv = parsedWeb.rest();
        }
        BootPlan boot;
        if (effectiveArgv.size() > 0 && effectiveArgv.get(0).equals("--boot")) {
            if (webPort != null) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "--web cannot be combined with --boot");
            }
            boot = BootPlan.split(effectiveArgv, cwd, env);
        } else if (packaged) {
            if (effectiveArgv.isEmpty()
                    || (effectiveArgv.size() == 1
                        && (effectiveArgv.get(0).equals(JavaScriptRuntime.TBOX_INIT_ENTRY)
                            || effectiveArgv.get(0).equals(JavaScriptRuntime.LEGACY_INIT_ENTRY)))) {
                boot = BootPlan.packaged(runningArtifact, effectiveArgv, cwd, env);
            } else {
                if (webPort != null) {
                    throw new KernelException(
                        ErrorCode.CONFIG_ERROR, "--web is only supported in interactive mode");
                }
                oneShot = true;
                boot = BootPlan.packagedOneShot(runningArtifact, parseOneShotArgs(effectiveArgv), cwd, env);
            }
        } else {
            boot = BootPlan.split(effectiveArgv, cwd, env);
        }
        if(boot.launcher().equals("tbox") || boot.launcher().equals("js")) {
            if(!boot.target().equals("init"))
                throw new KernelException(ErrorCode.ENTRY_NOT_FOUND,"Unsupported TBox/JS boot target: "+boot.target());
            try(var jar=new JarFile(boot.artifact().toFile())) {
                if(jar.getJarEntry(JavaScriptRuntime.INIT_RESOURCE)==null
                        || jar.getJarEntry(JavaScriptRuntime.SHELL_RESOURCE)==null
                        || jar.getJarEntry(JavaScriptRuntime.TBOX_RESOURCE)==null)
                    throw new KernelException(ErrorCode.ENTRY_NOT_FOUND,
                            "Embedded TBox init/shell resources are absent from boot artifact");
            }
            Path home=Path.of(System.getProperty("java.home")).toRealPath();
            validateHome(home);
            return new Prepared(boot,home,boot.launcher(),oneShot,webPort);
        }
        String entry=boot.launcher();
        if(!entry.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}.]*"))
            throw new KernelException(ErrorCode.ENTRY_NOT_FOUND,"Invalid managed launcher class");
        try(var jar=new JarFile(boot.artifact().toFile())) {
            if(jar.getJarEntry(entry.replace('.','/')+".class")==null)
                throw new KernelException(ErrorCode.ENTRY_NOT_FOUND,"Initial launcher is absent from selected boot artifact: "+boot.launcher());
        }
        Path home=Path.of(System.getProperty("java.home")).toRealPath();
        validateHome(home);
        return new Prepared(boot,home,entry,false,webPort);
    }

    private record WebOptionParse(Integer webPort, List<String> rest) {}

    private static WebOptionParse extractWebOption(List<String> argv) {
        Integer webPort = null;
        List<String> rest = new ArrayList<>(argv.size());
        int i = 0;
        while (i < argv.size()) {
            String arg = argv.get(i);
            if ("--".equals(arg) || "-c".equals(arg) || "--boot".equals(arg) || !arg.startsWith("-")) {
                rest.addAll(argv.subList(i, argv.size()));
                break;
            }
            if ("--web".equals(arg)) {
                if (webPort != null) {
                    throw new KernelException(ErrorCode.CONFIG_ERROR, "Duplicate --web option");
                }
                webPort = 0;
            } else if (arg.startsWith("--web=")) {
                if (webPort != null) {
                    throw new KernelException(ErrorCode.CONFIG_ERROR, "Duplicate --web option");
                }
                String value = arg.substring("--web=".length());
                if (value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
                    throw new KernelException(
                        ErrorCode.CONFIG_ERROR, "Invalid --web port: " + value);
                }
                int parsed;
                try {
                    parsed = Integer.parseInt(value);
                } catch (NumberFormatException ex) {
                    throw new KernelException(
                        ErrorCode.CONFIG_ERROR, "Invalid --web port: " + value);
                }
                if (parsed < 1 || parsed > 65535) {
                    throw new KernelException(
                        ErrorCode.CONFIG_ERROR, "--web port must be between 1 and 65535: " + parsed);
                }
                webPort = parsed;
            } else {
                rest.add(arg);
            }
            i++;
        }
        return new WebOptionParse(webPort, rest);
    }
    private static List<String> parseOneShotArgs(List<String> argv) {
        String first = argv.get(0);
        if ("-c".equals(first)) {
            if (argv.size() != 2) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "-c requires a single command string");
            }
            return List.of("-c", argv.get(1));
        }
        if ("--".equals(first)) {
            if (argv.size() < 2) {
                throw new KernelException(ErrorCode.CONFIG_ERROR, "-- requires a script file");
            }
            List<String> out = new ArrayList<>(argv.size());
            out.add("--file");
            out.addAll(argv.subList(1, argv.size()));
            return out;
        }
        if (first.startsWith("-")) {
            throw new KernelException(ErrorCode.CONFIG_ERROR, "Unknown option: " + first);
        }
        List<String> out = new ArrayList<>(argv.size() + 1);
        out.add("--file");
        out.addAll(argv);
        return out;
    }

    private static void validateHome(Path home) {
        if(!Files.isRegularFile(home.resolve("release"))||!Files.isRegularFile(home.resolve("lib/modules")))
            throw new KernelException(ErrorCode.START_FAILED,"Host java.home is not a complete supported modular JDK: "+home);
    }
    /** Embedding entry with explicit trusted-bootstrap location. No public Guest syscall is added. */
    public static int run(Prepared prepared,Path bootstrap,PrintStream diagnostics) throws Exception {
        try(var resources=new BootResources(prepared.boot().artifact())) {
            if(resources.read("/etc/runtime_dir.json").isPresent())
                throw new KernelException(ErrorCode.CONFIG_ERROR,"runtime_dir.json discovery schema is not implemented");
            try(var kernel=new JVK(prepared.hostJavaHome(),bootstrap,new JVK.Frontend(true,new VirtualTerminalService.Size(80,24),System.out,System.err,8192),terminalLimit())) {
                try(var console=new HostConsole(kernel.terminals(),() -> {var t=kernel.initialTerminal();return t==null?null:t.terminal();},System.in,diagnostics,!prepared.oneShot())) {
                var plan=prepared.boot();var argv=new ArrayList<String>();
                argv.add(prepared.entryClass()+":"+plan.target());argv.addAll(plan.arguments());
                var initRequest=new LaunchRequest("host",argv,plan.cwd(),plan.environment(),List.of(plan.artifact()));
                var execution=kernel.startInit(initRequest);
                if (prepared.webPort() != null) awaitWebStartup(kernel, execution);
                try(var web=prepared.webPort()!=null?new WebConsole(kernel,initRequest,prepared.webPort(),diagnostics):null) {
                    if(web!=null)web.start();
                    console.start();
                    java.util.concurrent.CompletableFuture.anyOf(
                        execution.cleanupCompletion(), kernel.shutdownCompletion()).get();
                }
                var outcome=execution.process().await();
                var stopped=kernel.requestShutdown(java.time.Duration.ofSeconds(10)).get();
                if(!stopped.complete())throw new KernelException(ErrorCode.TIMEOUT,"JVK shutdown unconfirmed: "+stopped.unconfirmed());
                if(outcome.state()==ProcessState.EXITED)return outcome.exitCode();
                diagnostics.println("INIT_FAILED: "+outcome.state()+" "+outcome.error()+" "+outcome.message());
                if(execution.diagnosticCause()!=null)diagnostics.println("INIT_CAUSE: "+execution.diagnosticCause());
                return outcome.state()==ProcessState.CANCELLED?137:1;
                }
            }
        }
    }

    // PID 1 enters RUNNING before init.js creates the Host VT. Do not even bind the port
    // until its shell reaches the same readiness barrier used by JVK.createTerminal().
    private static void awaitWebStartup(JVK kernel, RuntimeProvider.Execution init)
            throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (deadline - System.nanoTime() > 0) {
            var state = init.process().state();
            if (state.terminal() || state == ProcessState.STOPPING) {
                throw new KernelException(ErrorCode.START_FAILED,
                    "PID 1 ended before Web Console startup: " + state, init.diagnosticCause());
            }
            var host = kernel.initialTerminal();
            if (state == ProcessState.RUNNING && host != null) {
                var shell = host.execution();
                var shellState = shell.process().state();
                if (shellState.terminal() || shellState == ProcessState.STOPPING
                        || !host.terminal().hostConsole() || kernel.terminals().closing(host.terminal().id())) {
                    throw new KernelException(ErrorCode.START_FAILED,
                        "Host terminal unavailable before Web Console startup: " + shellState,
                        shell.diagnosticCause());
                }
                if (shellState == ProcessState.RUNNING) {
                    var ready = shell.readyCompletion();
                    if (ready.isDone() && !ready.isCompletedExceptionally()) return;
                }
            }
            Thread.sleep(20L);
        }
        throw new KernelException(ErrorCode.TIMEOUT,
            "Web Console waited 30s for PID 1 and the Host terminal shell to become ready");
    }

    private static int terminalLimit() {
        try {
            int limit=Integer.parseInt(System.getProperty("espressh.vts.maxTerminals","64"));
            if(limit<=0)throw new NumberFormatException("must be positive");
            return limit;
        } catch(NumberFormatException invalid) {
            throw new KernelException(ErrorCode.CONFIG_ERROR,"Invalid espressh.vts.maxTerminals");
        }
    }

    public static void main(String[] args) {
        int status;
        try {
            Path artifact=Path.of(HostLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            var prepared=prepare(artifact,List.of(args),Path.of(System.getProperty("user.dir")),System.getenv());
            status=run(prepared,artifact,System.err);
        } catch(Exception failure) {
            String code=failure instanceof KernelException kernel?kernel.code().name():"START_FAILED";
            System.err.println("panic: "+code+": "+failure.getMessage());status=1;
        } catch(LinkageError failure) {System.err.println("panic: START_FAILED: "+failure);status=1;}
        System.exit(status);
    }
}
