package com.tango.nodeagent.service;

import com.tango.nodeagent.Main;
import com.tango.nodeagent.config.ConfigException;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class ServiceManager {

    public static final String LINUX_SERVICE_NAME = "swago-gpu-agent.service";
    public static final String MACOS_SERVICE_LABEL = "com.swago.gpu-agent";
    public static final String WINDOWS_TASK_NAME = "SwagoGpuAgent";

    public enum OsType {
        LINUX,
        MACOS,
        WINDOWS
    }

    public record CommandResult(int exitCode, String output) {
    }

    @FunctionalInterface
    public interface CommandExecutor {
        CommandResult run(List<String> command) throws IOException, InterruptedException;
    }

    private final OsType osType;
    private final Path homeDir;
    private final String userName;
    private final CommandExecutor executor;

    public ServiceManager() {
        this(
                detectOs(System.getProperty("os.name", "")),
                Path.of(System.getProperty("user.home", ".")),
                System.getProperty("user.name", ""),
                ServiceManager::runProcess
        );
    }

    public ServiceManager(OsType osType, Path homeDir, String userName, CommandExecutor executor) {
        this.osType = osType;
        this.homeDir = homeDir;
        this.userName = userName != null ? userName : "";
        this.executor = executor;
    }

    public static OsType detectOs(String osName) {
        String lower = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (lower.contains("win")) {
            return OsType.WINDOWS;
        }
        if (lower.contains("mac") || lower.contains("darwin")) {
            return OsType.MACOS;
        }
        if (lower.contains("nux") || lower.contains("nix") || lower.contains("aix")) {
            return OsType.LINUX;
        }
        throw new ConfigException("unsupported operating system for service management: " + osName);
    }

    public static List<String> resolveAgentInvocation(Path configPath, boolean debug) {
        List<String> base = detectCurrentExecutable();
        List<String> cmd = new ArrayList<>(base);
        cmd.add("start");
        if (configPath != null) {
            cmd.add("--config");
            cmd.add(configPath.toAbsolutePath().normalize().toString());
        }
        if (debug) {
            cmd.add("-D");
        }
        return List.copyOf(cmd);
    }

    private static List<String> detectCurrentExecutable() {
        Optional<String> currentCmd = ProcessHandle.current().info().command();
        if (currentCmd.isPresent()) {
            Path cmdPath = Path.of(currentCmd.get()).toAbsolutePath().normalize();
            String fileName = cmdPath.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!fileName.equals("java") && !fileName.equals("java.exe")
                    && !fileName.equals("javaw") && !fileName.equals("javaw.exe")) {
                return List.of(cmdPath.toString());
            }
            Path jarPath = detectCodeSourceJar();
            if (jarPath != null) {
                return List.of(cmdPath.toString(), "-jar", jarPath.toString());
            }
        }
        return List.of("swago-gpu-agent");
    }

    private static Path detectCodeSourceJar() {
        try {
            var codeSource = Main.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                URI uri = codeSource.getLocation().toURI();
                Path path = Path.of(uri).toAbsolutePath().normalize();
                if (Files.isRegularFile(path) && path.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    return path;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public String install(List<String> agentCommand, boolean systemScope) {
        if (agentCommand == null || agentCommand.isEmpty()) {
            throw new ConfigException("service command must not be empty");
        }
        return switch (osType) {
            case LINUX -> installLinux(agentCommand, systemScope);
            case MACOS -> installMacOs(agentCommand, systemScope);
            case WINDOWS -> installWindows(agentCommand, systemScope);
        };
    }

    public String uninstall(boolean systemScope) {
        return switch (osType) {
            case LINUX -> uninstallLinux(systemScope);
            case MACOS -> uninstallMacOs(systemScope);
            case WINDOWS -> uninstallWindows();
        };
    }

    public String start(boolean systemScope) {
        return switch (osType) {
            case LINUX -> controlLinux("start", systemScope);
            case MACOS -> startMacOs(systemScope);
            case WINDOWS -> {
                CommandResult res = execRequired(List.of("schtasks.exe", "/Run", "/TN", WINDOWS_TASK_NAME), "start Windows scheduled task");
                yield "Started Windows background task '" + WINDOWS_TASK_NAME + "'" + formatDetail(res.output());
            }
        };
    }

    public String stop(boolean systemScope) {
        return switch (osType) {
            case LINUX -> controlLinux("stop", systemScope);
            case MACOS -> stopMacOs(systemScope);
            case WINDOWS -> {
                CommandResult res = execRequired(List.of("schtasks.exe", "/End", "/TN", WINDOWS_TASK_NAME), "stop Windows scheduled task");
                yield "Stopped Windows background task '" + WINDOWS_TASK_NAME + "'" + formatDetail(res.output());
            }
        };
    }

    public String restart(boolean systemScope) {
        return switch (osType) {
            case LINUX -> controlLinux("restart", systemScope);
            case MACOS -> {
                stopMacOs(systemScope);
                yield startMacOs(systemScope);
            }
            case WINDOWS -> {
                execBestEffort(List.of("schtasks.exe", "/End", "/TN", WINDOWS_TASK_NAME));
                CommandResult res = execRequired(List.of("schtasks.exe", "/Run", "/TN", WINDOWS_TASK_NAME), "restart Windows scheduled task");
                yield "Restarted Windows background task '" + WINDOWS_TASK_NAME + "'" + formatDetail(res.output());
            }
        };
    }

    public String status(boolean systemScope) {
        return switch (osType) {
            case LINUX -> statusLinux(systemScope);
            case MACOS -> statusMacOs(systemScope);
            case WINDOWS -> statusWindows();
        };
    }

    public Path serviceDefinitionPath(boolean systemScope) {
        return switch (osType) {
            case LINUX -> systemScope
                    ? Path.of("/etc/systemd/system", LINUX_SERVICE_NAME)
                    : homeDir.resolve(".config").resolve("systemd").resolve("user").resolve(LINUX_SERVICE_NAME);
            case MACOS -> systemScope
                    ? Path.of("/Library/LaunchDaemons", MACOS_SERVICE_LABEL + ".plist")
                    : homeDir.resolve("Library").resolve("LaunchAgents").resolve(MACOS_SERVICE_LABEL + ".plist");
            case WINDOWS -> homeDir.resolve(".swago-gpu-agent").resolve("service-task.xml");
        };
    }

    public String generateSystemdUnit(List<String> agentCommand, boolean systemScope) {
        StringBuilder execStart = new StringBuilder();
        for (int i = 0; i < agentCommand.size(); i++) {
            if (i > 0) {
                execStart.append(' ');
            }
            execStart.append(escapeSystemdArg(agentCommand.get(i)));
        }
        String wantedBy = systemScope ? "multi-user.target" : "default.target";
        return "[Unit]\n"
                + "Description=Swago GPU Node Agent\n"
                + "After=network-online.target\n"
                + "Wants=network-online.target\n"
                + "\n"
                + "[Service]\n"
                + "Type=simple\n"
                + "ExecStart=" + execStart + "\n"
                + "Restart=always\n"
                + "RestartSec=5\n"
                + "StandardOutput=journal\n"
                + "StandardError=journal\n"
                + "\n"
                + "[Install]\n"
                + "WantedBy=" + wantedBy + "\n";
    }

    public String generateLaunchdPlist(List<String> agentCommand, boolean systemScope) {
        Path logDir = systemScope
                ? Path.of("/Library/Logs")
                : homeDir.resolve("Library").resolve("Logs");
        String stdoutLog = logDir.resolve("swago-gpu-agent.log").toString();
        String stderrLog = logDir.resolve("swago-gpu-agent.err.log").toString();

        StringBuilder argsXml = new StringBuilder();
        for (String arg : agentCommand) {
            argsXml.append("        <string>").append(escapeXml(arg)).append("</string>\n");
        }

        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n"
                + "<dict>\n"
                + "    <key>Label</key>\n"
                + "    <string>" + MACOS_SERVICE_LABEL + "</string>\n"
                + "    <key>ProgramArguments</key>\n"
                + "    <array>\n"
                + argsXml
                + "    </array>\n"
                + "    <key>RunAtLoad</key>\n"
                + "    <true/>\n"
                + "    <key>KeepAlive</key>\n"
                + "    <true/>\n"
                + "    <key>StandardOutPath</key>\n"
                + "    <string>" + escapeXml(stdoutLog) + "</string>\n"
                + "    <key>StandardErrorPath</key>\n"
                + "    <string>" + escapeXml(stderrLog) + "</string>\n"
                + "</dict>\n"
                + "</plist>\n";
    }

    public String generateWindowsTaskXml(List<String> agentCommand, boolean systemScope) {
        String command = agentCommand.get(0);
        StringBuilder arguments = new StringBuilder();
        for (int i = 1; i < agentCommand.size(); i++) {
            if (i > 1) {
                arguments.append(' ');
            }
            arguments.append(quoteWindowsArg(agentCommand.get(i)));
        }

        String triggerXml = systemScope
                ? "    <BootTrigger>\n      <Enabled>true</Enabled>\n    </BootTrigger>\n"
                : "    <LogonTrigger>\n      <Enabled>true</Enabled>\n    </LogonTrigger>\n";

        String principalXml = systemScope
                ? "    <Principal id=\"Author\">\n      <UserId>S-1-5-18</UserId>\n      <RunLevel>HighestAvailable</RunLevel>\n    </Principal>\n"
                : "    <Principal id=\"Author\">\n      <LogonType>InteractiveToken</LogonType>\n      <RunLevel>LeastPrivilege</RunLevel>\n    </Principal>\n";

        String argsElement = arguments.length() > 0
                ? "      <Arguments>" + escapeXml(arguments.toString()) + "</Arguments>\n"
                : "";

        return "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\n"
                + "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\n"
                + "  <RegistrationInfo>\n"
                + "    <Description>Swago GPU Node Agent background service</Description>\n"
                + "  </RegistrationInfo>\n"
                + "  <Triggers>\n"
                + triggerXml
                + "  </Triggers>\n"
                + "  <Principals>\n"
                + principalXml
                + "  </Principals>\n"
                + "  <Settings>\n"
                + "    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>\n"
                + "    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\n"
                + "    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\n"
                + "    <AllowHardTerminate>true</AllowHardTerminate>\n"
                + "    <StartWhenAvailable>true</StartWhenAvailable>\n"
                + "    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>\n"
                + "    <AllowStartOnDemand>true</AllowStartOnDemand>\n"
                + "    <Enabled>true</Enabled>\n"
                + "    <Hidden>true</Hidden>\n"
                + "    <RunOnlyIfIdle>false</RunOnlyIfIdle>\n"
                + "    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>\n"
                + "    <RestartOnFailure>\n"
                + "      <Interval>PT1M</Interval>\n"
                + "      <Count>999</Count>\n"
                + "    </RestartOnFailure>\n"
                + "  </Settings>\n"
                + "  <Actions Context=\"Author\">\n"
                + "    <Exec>\n"
                + "      <Command>" + escapeXml(command) + "</Command>\n"
                + argsElement
                + "    </Exec>\n"
                + "  </Actions>\n"
                + "</Task>\n";
    }

    private String installLinux(List<String> agentCommand, boolean systemScope) {
        Path unitPath = serviceDefinitionPath(systemScope);
        writeFile(unitPath, generateSystemdUnit(agentCommand, systemScope), StandardCharsets.UTF_8);
        execRequired(systemctlCmd(systemScope, "daemon-reload"), "reload systemd daemon");
        execRequired(systemctlCmd(systemScope, "enable", "--now", LINUX_SERVICE_NAME), "enable and start systemd service");
        if (!systemScope && !userName.isBlank()) {
            execBestEffort(List.of("loginctl", "enable-linger", userName));
        }
        String scopeLabel = systemScope ? "system" : "user";
        return "Installed and started systemd " + scopeLabel + " service at " + unitPath;
    }

    private String uninstallLinux(boolean systemScope) {
        Path unitPath = serviceDefinitionPath(systemScope);
        execBestEffort(systemctlCmd(systemScope, "disable", "--now", LINUX_SERVICE_NAME));
        deleteIfExists(unitPath);
        execBestEffort(systemctlCmd(systemScope, "daemon-reload"));
        return "Uninstalled systemd service (" + unitPath + ")";
    }

    private String controlLinux(String action, boolean systemScope) {
        execRequired(systemctlCmd(systemScope, action, LINUX_SERVICE_NAME), action + " systemd service");
        return "Executed 'systemctl " + (systemScope ? "" : "--user ") + action + " " + LINUX_SERVICE_NAME + "'";
    }

    private String statusLinux(boolean systemScope) {
        Path unitPath = serviceDefinitionPath(systemScope);
        CommandResult res = execBestEffort(systemctlCmd(systemScope, "status", "--no-pager", LINUX_SERVICE_NAME));
        if (!Files.exists(unitPath) && (res == null || res.exitCode() != 0)) {
            return "Service is not installed (" + unitPath + ")";
        }
        return res != null && !res.output().isBlank()
                ? res.output().trim()
                : "Service file present at " + unitPath;
    }

    private String installMacOs(List<String> agentCommand, boolean systemScope) {
        Path plistPath = serviceDefinitionPath(systemScope);
        writeFile(plistPath, generateLaunchdPlist(agentCommand, systemScope), StandardCharsets.UTF_8);
        String domain = macDomain(systemScope);
        execBestEffort(List.of("launchctl", "bootout", domain + "/" + MACOS_SERVICE_LABEL));
        CommandResult res = execBestEffort(List.of("launchctl", "bootstrap", domain, plistPath.toString()));
        if (res == null || res.exitCode() != 0) {
            execRequired(List.of("launchctl", "load", "-w", plistPath.toString()), "load launchd service");
        }
        String scopeLabel = systemScope ? "LaunchDaemon" : "LaunchAgent";
        return "Installed and started macOS " + scopeLabel + " at " + plistPath;
    }

    private String uninstallMacOs(boolean systemScope) {
        Path plistPath = serviceDefinitionPath(systemScope);
        String domain = macDomain(systemScope);
        CommandResult res = execBestEffort(List.of("launchctl", "bootout", domain + "/" + MACOS_SERVICE_LABEL));
        if (res == null || res.exitCode() != 0) {
            execBestEffort(List.of("launchctl", "unload", "-w", plistPath.toString()));
        }
        deleteIfExists(plistPath);
        return "Uninstalled macOS launchd service (" + plistPath + ")";
    }

    private String startMacOs(boolean systemScope) {
        Path plistPath = serviceDefinitionPath(systemScope);
        if (!Files.exists(plistPath)) {
            throw new ConfigException("macOS service is not installed at " + plistPath + "; run 'swago-gpu-agent service install' first");
        }
        String domain = macDomain(systemScope);
        CommandResult res = execBestEffort(List.of("launchctl", "kickstart", "-k", domain + "/" + MACOS_SERVICE_LABEL));
        if (res == null || res.exitCode() != 0) {
            CommandResult boot = execBestEffort(List.of("launchctl", "bootstrap", domain, plistPath.toString()));
            if (boot == null || boot.exitCode() != 0) {
                execRequired(List.of("launchctl", "load", "-w", plistPath.toString()), "start launchd service");
            }
        }
        return "Started macOS launchd service '" + MACOS_SERVICE_LABEL + "'";
    }

    private String stopMacOs(boolean systemScope) {
        Path plistPath = serviceDefinitionPath(systemScope);
        String domain = macDomain(systemScope);
        CommandResult res = execBestEffort(List.of("launchctl", "bootout", domain + "/" + MACOS_SERVICE_LABEL));
        if (res == null || res.exitCode() != 0) {
            execBestEffort(List.of("launchctl", "unload", plistPath.toString()));
        }
        return "Stopped macOS launchd service '" + MACOS_SERVICE_LABEL + "'";
    }

    private String statusMacOs(boolean systemScope) {
        Path plistPath = serviceDefinitionPath(systemScope);
        String domain = macDomain(systemScope);
        CommandResult res = execBestEffort(List.of("launchctl", "print", domain + "/" + MACOS_SERVICE_LABEL));
        if (res != null && res.exitCode() == 0) {
            return "macOS launchd service '" + MACOS_SERVICE_LABEL + "' is loaded (" + plistPath + ")";
        }
        if (!Files.exists(plistPath)) {
            return "Service is not installed (" + plistPath + ")";
        }
        return "macOS launchd service '" + MACOS_SERVICE_LABEL + "' is installed at " + plistPath + " but not currently running";
    }

    private String macDomain(boolean systemScope) {
        if (systemScope) {
            return "system";
        }
        CommandResult uidRes = execBestEffort(List.of("id", "-u"));
        String uid = uidRes != null && uidRes.exitCode() == 0 && !uidRes.output().isBlank()
                ? uidRes.output().trim()
                : "501";
        return "gui/" + uid;
    }

    private String installWindows(List<String> agentCommand, boolean systemScope) {
        Path xmlPath = serviceDefinitionPath(systemScope);
        writeFile(xmlPath, generateWindowsTaskXml(agentCommand, systemScope), StandardCharsets.UTF_16LE);
        execRequired(
                List.of("schtasks.exe", "/Create", "/TN", WINDOWS_TASK_NAME, "/XML", xmlPath.toString(), "/F"),
                "register Windows scheduled task"
        );
        execRequired(
                List.of("schtasks.exe", "/Run", "/TN", WINDOWS_TASK_NAME),
                "start Windows scheduled task"
        );
        String triggerLabel = systemScope ? "system boot (SYSTEM)" : "user logon";
        return "Installed and started Windows background task '" + WINDOWS_TASK_NAME + "' (auto-start on " + triggerLabel + ")";
    }

    private String uninstallWindows() {
        execBestEffort(List.of("schtasks.exe", "/End", "/TN", WINDOWS_TASK_NAME));
        execRequired(
                List.of("schtasks.exe", "/Delete", "/TN", WINDOWS_TASK_NAME, "/F"),
                "remove Windows scheduled task"
        );
        deleteIfExists(serviceDefinitionPath(false));
        return "Uninstalled Windows background task '" + WINDOWS_TASK_NAME + "'";
    }

    private String statusWindows() {
        CommandResult res = execBestEffort(List.of("schtasks.exe", "/Query", "/TN", WINDOWS_TASK_NAME, "/FO", "LIST", "/V"));
        if (res == null || res.exitCode() != 0) {
            return "Service is not installed (Windows task '" + WINDOWS_TASK_NAME + "' not found)";
        }
        return res.output().trim();
    }

    private static List<String> systemctlCmd(boolean systemScope, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("systemctl");
        if (!systemScope) {
            cmd.add("--user");
        }
        for (String arg : args) {
            cmd.add(arg);
        }
        return cmd;
    }

    private CommandResult execRequired(List<String> command, String actionDescription) {
        try {
            CommandResult res = executor.run(command);
            if (res.exitCode() != 0) {
                throw new ConfigException("failed to " + actionDescription + " (exit " + res.exitCode() + ")"
                        + (res.output() != null && !res.output().isBlank() ? ": " + res.output().trim() : ""));
            }
            return res;
        } catch (IOException e) {
            throw new ConfigException("failed to " + actionDescription + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfigException("interrupted while trying to " + actionDescription, e);
        }
    }

    private CommandResult execBestEffort(List<String> command) {
        try {
            return executor.run(command);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    private static CommandResult runProcess(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        CompletableFuture<String> outputFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
        try {
            boolean finished = process.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("command timed out: " + String.join(" ", command));
            }
            String output = outputFuture.get(1, TimeUnit.SECONDS);
            return new CommandResult(process.exitValue(), output);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            process.destroyForcibly();
            throw new IOException("failed to read command output: " + String.join(" ", command), e);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static void writeFile(Path path, String content, java.nio.charset.Charset charset) {
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (StandardCharsets.UTF_16LE.equals(charset)) {
                byte[] bom = new byte[]{(byte) 0xFF, (byte) 0xFE};
                byte[] body = content.getBytes(StandardCharsets.UTF_16LE);
                byte[] combined = new byte[bom.length + body.length];
                System.arraycopy(bom, 0, combined, 0, bom.length);
                System.arraycopy(body, 0, combined, bom.length, body.length);
                Files.write(path, combined);
            } else {
                Files.writeString(path, content, charset);
            }
        } catch (IOException e) {
            throw new ConfigException("failed to write service definition " + path + ": " + e.getMessage(), e);
        }
    }

    private static void deleteIfExists(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new ConfigException("failed to delete service definition " + path + ": " + e.getMessage(), e);
        }
    }

    private static String escapeSystemdArg(String arg) {
        if (arg.indexOf(' ') >= 0 || arg.indexOf('"') >= 0 || arg.indexOf('\\') >= 0 || arg.indexOf('\t') >= 0) {
            return "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return arg;
    }

    private static String quoteWindowsArg(String arg) {
        if (arg.indexOf(' ') >= 0 || arg.indexOf('"') >= 0 || arg.indexOf('\t') >= 0) {
            return "\"" + arg.replace("\"", "\\\"") + "\"";
        }
        return arg;
    }

    private static String escapeXml(String input) {
        return input
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String formatDetail(String output) {
        if (output == null || output.isBlank()) {
            return "";
        }
        return "\n" + output.trim();
    }
}
