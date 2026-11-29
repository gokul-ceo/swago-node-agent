package com.tango.nodeagent.config;

import com.tango.nodeagent.adapters.OllamaAdapter;
import com.tango.nodeagent.hardware.CpuOnlyProbe;
import com.tango.nodeagent.ports.HardwareProbe;
import com.tango.nodeagent.ports.RuntimeAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConfigLoaderAndValidatorTest {

    @TempDir
    Path tempDir;

    @Test
    void enforcesPrecedenceCliOverEnvOverYamlOverDefaults() throws Exception {
        Path yamlPath = tempDir.resolve("config.yaml");
        Files.writeString(yamlPath, """
                node:
                  name: yaml-node
                  max_concurrency: 4
                coordinator:
                  url: wss://yaml.example.com/ws
                runtime:
                  type: ollama
                  url: http://127.0.0.1:11434
                models:
                  - runtime_ref: "llama3.2:3b"
                    canonical_id: "llama-3.2-3b-instruct-q4"
                heartbeat:
                  interval_seconds: 10
                logging:
                  level: warn
                """);

        Map<String, String> env = Map.of(
                "GPUPOOL_TOKEN", "env-secret-token",
                "GPUPOOL_NODE_NAME", "env-node",
                "GPUPOOL_MAX_CONCURRENCY", "3",
                "GPUPOOL_LOG_LEVEL", "info"
        );

        CliArgs cli = CliArgs.parse(new String[]{
                "--config", yamlPath.toString(),
                "--max-concurrency", "2",
                "--log-level", "debug"
        });

        AgentConfig cfg = ConfigLoader.load(cli, env);

        assertEquals("env-node", cfg.node().name());
        assertEquals(2, cfg.node().maxConcurrency());
        assertEquals("wss://yaml.example.com/ws", cfg.coordinator().url());
        assertEquals("env-secret-token", cfg.coordinator().token());
        assertEquals(AgentConfig.TokenSource.ENV, cfg.coordinator().tokenSource());
        assertEquals("ollama", cfg.runtime().type());
        assertEquals(10, cfg.heartbeat().intervalSeconds());
        assertEquals("debug", cfg.logging().level());
        assertEquals(1, cfg.models().size());
        assertEquals("llama-3.2-3b-instruct-q4", cfg.models().getFirst().canonicalId());
        assertFalse(cfg.coordinator().toString().contains("env-secret-token"));
    }

    @Test
    void tokenFileFlagOverridesEnvToken() throws Exception {
        Path tokenFile = tempDir.resolve("token");
        Files.writeString(tokenFile, "file-secret-123\n");

        CliArgs cli = CliArgs.parse(new String[]{
                "--token-file", tokenFile.toString()
        });

        AgentConfig cfg = ConfigLoader.load(cli, Map.of("GPUPOOL_TOKEN", "env-token"));
        assertEquals("file-secret-123", cfg.coordinator().token());
        assertEquals(AgentConfig.TokenSource.CLI_FILE, cfg.coordinator().tokenSource());
        assertEquals("off", cfg.logging().level());
    }

    @Test
    void rejectsTokenCliFlagForSecurity() {
        ConfigException ex = assertThrows(ConfigException.class,
                () -> CliArgs.parse(new String[]{"--token", "secret"}));
        assertTrue(ex.getMessage().contains("GPUPOOL_TOKEN"));
    }

    @Test
    void failFastValidationCatchesInvalidConfig() {
        CliArgs cli = CliArgs.parse(new String[]{
                "--max-concurrency", "0"
        });
        AgentConfig cfg = ConfigLoader.load(cli, Map.of("GPUPOOL_TOKEN", "tok"));

        ConfigException ex = assertThrows(ConfigException.class,
                () -> StartupValidator.validateStaticConfig(cfg));
        assertTrue(ex.getMessage().contains("max_concurrency"));
    }

    @Test
    void failFastValidationCatchesMissingToken() {
        CliArgs cli = CliArgs.parse(new String[]{"start"});
        AgentConfig cfg = ConfigLoader.load(cli, Map.of());

        ConfigException ex = assertThrows(ConfigException.class,
                () -> StartupValidator.validateStaticConfig(cfg));
        assertTrue(ex.getMessage().contains("GPUPOOL_TOKEN"));
    }

    @Test
    void failFastValidationReportsUnreachableOllamaClearly() {
        OllamaAdapter unreachable = new OllamaAdapter("http://127.0.0.1:1", 5);
        ConfigException ex = assertThrows(ConfigException.class,
                () -> StartupValidator.validateDependencies(new CpuOnlyProbe(), unreachable));
        assertTrue(ex.getMessage().contains("runtime unreachable at http://127.0.0.1:1 - is Ollama running?"),
                "Actual message: " + ex.getMessage());
    }

    @Test
    void failFastValidationReportsFailingHardwareProbe() {
        HardwareProbe brokenProbe = new HardwareProbe() {
            @Override
            public String name() {
                return "nvidia";
            }

            @Override
            public StaticFacts probeStatic() throws ProbeException {
                throw new ProbeException("nvidia-smi not found");
            }

            @Override
            public DynamicMetrics probeDynamic() {
                return null;
            }
        };

        RuntimeAdapter noopAdapter = new RuntimeAdapter() {
            @Override public String type() { return "ollama"; }
            @Override public String baseUrl() { return "http://127.0.0.1:11434"; }
            @Override public void healthCheck() {}
            @Override public java.util.List<RuntimeModel> listModels() { return java.util.List.of(); }
            @Override public InferenceOutput infer(InferenceInput input, java.util.function.Consumer<String> chunkConsumer, CancellationToken cancelToken) { return new InferenceOutput("", 0, 0, "stop"); }
        };

        ConfigException ex = assertThrows(ConfigException.class,
                () -> StartupValidator.validateDependencies(brokenProbe, noopAdapter));
        assertTrue(ex.getMessage().contains("hardware probe 'nvidia' failed"));
    }

    @Test
    void ngrokStyleConfigCommandsAndDebugModeWork() {
        Path cfgFile = tempDir.resolve("swago-config.yaml");

        CliArgs addCmd = CliArgs.parse(new String[]{
                "config", "add-authtoken", "tgp_test_token_123",
                "--node-name", "my-cli-node",
                "--config", cfgFile.toString()
        });
        assertEquals("config", addCmd.command());
        assertEquals("add-authtoken", addCmd.subcommand());
        assertEquals("tgp_test_token_123", addCmd.subcommandArg());

        ConfigStore.saveAuthtoken(cfgFile, addCmd.subcommandArg(), addCmd.nodeName(), addCmd.runtimeType());

        CliArgs startCmd = CliArgs.parse(new String[]{"start", "--config", cfgFile.toString()});
        assertEquals("start", startCmd.command());
        assertFalse(startCmd.debug());

        AgentConfig loaded = ConfigLoader.load(startCmd, Map.of());
        assertDoesNotThrow(() -> StartupValidator.validateStaticConfig(loaded));
        assertEquals("tgp_test_token_123", loaded.coordinator().token());
        assertEquals(ConfigLoader.DEFAULT_COORDINATOR_URL, loaded.coordinator().url());
        assertEquals("my-cli-node", loaded.node().name());
        assertEquals("auto", loaded.runtime().type());
        assertEquals("off", loaded.logging().level());

        CliArgs debugFlagCmd = CliArgs.parse(new String[]{"start", "-D", "--config", cfgFile.toString()});
        assertTrue(debugFlagCmd.debug());
        assertEquals("debug", ConfigLoader.load(debugFlagCmd, Map.of()).logging().level());

        CliArgs debugWordCmd = CliArgs.parse(new String[]{"debug", "--config", cfgFile.toString()});
        assertEquals("start", debugWordCmd.command());
        assertTrue(debugWordCmd.debug());
        assertEquals("debug", ConfigLoader.load(debugWordCmd, Map.of()).logging().level());

        CliArgs startDebugWordCmd = CliArgs.parse(new String[]{"start", "debug", "--config", cfgFile.toString()});
        assertTrue(startDebugWordCmd.debug());
        assertEquals("debug", ConfigLoader.load(startDebugWordCmd, Map.of()).logging().level());
    }

    @Test
    void defaultsToTlsCoordinatorAndRejectsPlaintextRemoteWs() {
        assertEquals("wss://bend.theswagostack.in/ws", ConfigLoader.DEFAULT_COORDINATOR_URL);

        CliArgs cli = CliArgs.parse(new String[]{"start"});
        AgentConfig remotePlaintext = ConfigLoader.load(cli, Map.of(
                "GPUPOOL_TOKEN", "tok",
                "GPUPOOL_COORDINATOR_URL", "ws://bend.theswagostack.in/ws"
        ));
        ConfigException ex = assertThrows(ConfigException.class,
                () -> StartupValidator.validateStaticConfig(remotePlaintext));
        assertTrue(ex.getMessage().contains("must use wss://"));

        AgentConfig localDev = ConfigLoader.load(cli, Map.of(
                "GPUPOOL_TOKEN", "tok",
                "GPUPOOL_COORDINATOR_URL", "ws://localhost:8080/ws"
        ));
        assertDoesNotThrow(() -> StartupValidator.validateStaticConfig(localDev));
    }

    @Test
    void normalizesHttpAndHttpsCoordinatorUrlsToWebSocket() {
        assertEquals("wss://bend.theswagostack.in/ws", ConfigLoader.normalizeCoordinatorUrl("https://bend.theswagostack.in"));
        assertEquals("wss://bend.theswagostack.in/ws", ConfigLoader.normalizeCoordinatorUrl("https://bend.theswagostack.in/"));
        assertEquals("wss://bend.theswagostack.in/custom", ConfigLoader.normalizeCoordinatorUrl("https://bend.theswagostack.in/custom"));
        assertEquals("ws://localhost:8080/ws", ConfigLoader.normalizeCoordinatorUrl("http://localhost:8080"));
        assertEquals("wss://bend.theswagostack.in/ws", ConfigLoader.normalizeCoordinatorUrl("wss://bend.theswagostack.in"));

        CliArgs cli = CliArgs.parse(new String[]{"start"});
        AgentConfig httpsCfg = ConfigLoader.load(cli, Map.of(
                "GPUPOOL_TOKEN", "tok",
                "GPUPOOL_COORDINATOR_URL", "https://bend.theswagostack.in"
        ));
        assertEquals("wss://bend.theswagostack.in/ws", httpsCfg.coordinator().url());
        assertDoesNotThrow(() -> StartupValidator.validateStaticConfig(httpsCfg));
    }
}
