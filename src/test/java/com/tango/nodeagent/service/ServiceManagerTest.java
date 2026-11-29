package com.tango.nodeagent.service;

import com.tango.nodeagent.config.CliArgs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ServiceManagerTest {

    @Test
    void parsesServiceCliArguments() {
        CliArgs install = CliArgs.parse(new String[]{"service", "install", "--system", "--config", "/etc/swago/config.yaml", "-D"});
        assertEquals("service", install.command());
        assertEquals("install", install.subcommand());
        assertTrue(install.systemScope());
        assertEquals("/etc/swago/config.yaml", install.configPath());
        assertTrue(install.debug());

        CliArgs status = CliArgs.parse(new String[]{"service", "status"});
        assertEquals("service", status.command());
        assertEquals("status", status.subcommand());
        assertFalse(status.systemScope());

        CliArgs uninstall = CliArgs.parse(new String[]{"service", "uninstall", "--system"});
        assertEquals("service", uninstall.command());
        assertEquals("uninstall", uninstall.subcommand());
        assertTrue(uninstall.systemScope());
    }

    @Test
    void generatesAndInstallsLinuxSystemdUserService(@TempDir Path tempHome) throws Exception {
        List<List<String>> executed = new ArrayList<>();
        ServiceManager mgr = new ServiceManager(
                ServiceManager.OsType.LINUX,
                tempHome,
                "alice",
                cmd -> {
                    executed.add(cmd);
                    return new ServiceManager.CommandResult(0, "ok");
                }
        );

        List<String> agentCmd = List.of("/home/alice/.local/bin/swago-gpu-agent", "start", "--config", "/home/alice/my config/config.yaml");
        String result = mgr.install(agentCmd, false);
        assertTrue(result.contains("systemd user service"));

        Path unitFile = tempHome.resolve(".config/systemd/user/swago-gpu-agent.service");
        assertTrue(Files.isRegularFile(unitFile));
        String unit = Files.readString(unitFile, StandardCharsets.UTF_8);
        assertTrue(unit.contains("ExecStart=/home/alice/.local/bin/swago-gpu-agent start --config \"/home/alice/my config/config.yaml\""));
        assertTrue(unit.contains("Restart=always"));
        assertTrue(unit.contains("WantedBy=default.target"));

        assertTrue(executed.contains(List.of("systemctl", "--user", "daemon-reload")));
        assertTrue(executed.contains(List.of("systemctl", "--user", "enable", "--now", "swago-gpu-agent.service")));
        assertTrue(executed.contains(List.of("loginctl", "enable-linger", "alice")));

        String uninstallResult = mgr.uninstall(false);
        assertTrue(uninstallResult.contains("Uninstalled"));
        assertFalse(Files.exists(unitFile));
    }

    @Test
    void generatesLinuxSystemWideUnit() {
        ServiceManager mgr = new ServiceManager(
                ServiceManager.OsType.LINUX,
                Path.of("/root"),
                "root",
                cmd -> new ServiceManager.CommandResult(0, "")
        );
        String unit = mgr.generateSystemdUnit(List.of("/usr/local/bin/swago-gpu-agent", "start"), true);
        assertTrue(unit.contains("WantedBy=multi-user.target"));
        assertEquals(Path.of("/etc/systemd/system/swago-gpu-agent.service"), mgr.serviceDefinitionPath(true));
    }

    @Test
    void generatesAndInstallsMacOsLaunchAgent(@TempDir Path tempHome) throws Exception {
        List<List<String>> executed = new ArrayList<>();
        ServiceManager mgr = new ServiceManager(
                ServiceManager.OsType.MACOS,
                tempHome,
                "alice",
                cmd -> {
                    executed.add(cmd);
                    if (cmd.equals(List.of("id", "-u"))) {
                        return new ServiceManager.CommandResult(0, "501");
                    }
                    return new ServiceManager.CommandResult(0, "ok");
                }
        );

        String result = mgr.install(List.of("/Users/alice/.local/bin/swago-gpu-agent", "start", "--config", "/Users/alice/.swago-gpu-agent/config.yaml"), false);
        assertTrue(result.contains("LaunchAgent"));

        Path plistFile = tempHome.resolve("Library/LaunchAgents/com.swago.gpu-agent.plist");
        assertTrue(Files.isRegularFile(plistFile));
        String plist = Files.readString(plistFile, StandardCharsets.UTF_8);
        assertTrue(plist.contains("<string>com.swago.gpu-agent</string>"));
        assertTrue(plist.contains("<key>RunAtLoad</key>"));
        assertTrue(plist.contains("<key>KeepAlive</key>"));
        assertTrue(executed.contains(List.of("launchctl", "bootstrap", "gui/501", plistFile.toString())));

        assertTrue(mgr.status(false).contains("loaded"));

        mgr.uninstall(false);
        assertFalse(Files.exists(plistFile));
    }

    @Test
    void generatesAndInstallsWindowsScheduledTask(@TempDir Path tempHome) throws Exception {
        List<List<String>> executed = new ArrayList<>();
        ServiceManager mgr = new ServiceManager(
                ServiceManager.OsType.WINDOWS,
                tempHome,
                "alice",
                cmd -> {
                    executed.add(cmd);
                    return new ServiceManager.CommandResult(0, "SUCCESS");
                }
        );

        String installResult = mgr.install(List.of("C:\\Program Files\\swago\\swago-gpu-agent.exe", "start", "--config", "C:\\Users\\alice\\.swago-gpu-agent\\config.yaml"), false);
        assertTrue(installResult.contains("SwagoGpuAgent"));

        Path xmlPath = tempHome.resolve(".swago-gpu-agent/service-task.xml");
        assertTrue(Files.isRegularFile(xmlPath));
        String xml = mgr.generateWindowsTaskXml(List.of("C:\\swago\\swago-gpu-agent.exe", "start", "--config", "C:\\My Path\\config.yaml"), false);
        assertTrue(xml.contains("<LogonTrigger>"));
        assertTrue(xml.contains("<ExecutionTimeLimit>PT0S</ExecutionTimeLimit>"));
        assertTrue(xml.contains("<RestartOnFailure>"));
        assertTrue(xml.contains("<Arguments>start --config &quot;C:\\My Path\\config.yaml&quot;</Arguments>"));

        String systemXml = mgr.generateWindowsTaskXml(List.of("C:\\swago\\swago-gpu-agent.exe", "start"), true);
        assertTrue(systemXml.contains("<BootTrigger>"));
        assertTrue(systemXml.contains("<UserId>S-1-5-18</UserId>"));

        assertTrue(executed.contains(List.of("schtasks.exe", "/Create", "/TN", "SwagoGpuAgent", "/XML", xmlPath.toString(), "/F")));
        assertTrue(executed.contains(List.of("schtasks.exe", "/Run", "/TN", "SwagoGpuAgent")));

        mgr.uninstall(false);
        assertTrue(executed.contains(List.of("schtasks.exe", "/Delete", "/TN", "SwagoGpuAgent", "/F")));
        assertFalse(Files.exists(xmlPath));
    }
}
