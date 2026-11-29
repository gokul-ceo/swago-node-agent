package com.tango.nodeagent.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

public final class ConfigLoader {
    public static final int DEFAULT_MAX_CONCURRENCY = 1;
    public static final String FALLBACK_COORDINATOR_URL = "https://bend.theswagostack.in";
    public static final String DEFAULT_COORDINATOR_URL = loadBuildDefaultCoordinatorUrl();
    public static final String DEFAULT_RUNTIME_TYPE = "auto";
    public static final String DEFAULT_OLLAMA_URL = "http://127.0.0.1:11434";
    public static final String DEFAULT_OPENAI_URL = "http://127.0.0.1:8000";
    public static final String DEFAULT_DOCKER_URL = "docker://local";
    public static final String DEFAULT_HARDWARE_PROBE = "auto";
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 5;
    public static final String DEFAULT_LOG_LEVEL = "off";
    public static final int DEFAULT_RUNTIME_TIMEOUT_SECONDS = 300;
    public static final long DEFAULT_RECONNECT_INITIAL_MS = 1_000L;
    public static final long DEFAULT_RECONNECT_MAX_MS = 30_000L;

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    private ConfigLoader() {}

    public static AgentConfig load(CliArgs cli) {
        Path defaultPath = ConfigStore.defaultConfigPath();
        return load(cli, System.getenv(), Files.isRegularFile(defaultPath) ? defaultPath : null);
    }

    public static AgentConfig load(CliArgs cli, Map<String, String> env) {
        return load(cli, env, null);
    }

    public static AgentConfig load(CliArgs cli, Map<String, String> env, Path fallbackConfigPath) {
        String configPathStr = firstNonBlank(cli.configPath(), env.get("GPUPOOL_CONFIG"));
        RawYamlConfig yaml;
        if (configPathStr != null) {
            yaml = loadYaml(Path.of(configPathStr));
        } else if (fallbackConfigPath != null && Files.isRegularFile(fallbackConfigPath)) {
            yaml = loadYaml(fallbackConfigPath);
        } else {
            yaml = new RawYamlConfig();
        }

        String nodeName = firstNonBlank(
                cli.nodeName(),
                env.get("GPUPOOL_NODE_NAME"),
                yaml.node != null ? yaml.node.name : null,
                defaultNodeName()
        );

        Integer envMaxConcurrency = parseOptionalInt("GPUPOOL_MAX_CONCURRENCY", env.get("GPUPOOL_MAX_CONCURRENCY"));
        int maxConcurrency = firstNonNull(
                cli.maxConcurrency(),
                envMaxConcurrency,
                yaml.node != null ? yaml.node.maxConcurrency : null,
                DEFAULT_MAX_CONCURRENCY
        );

        String coordinatorUrl = normalizeCoordinatorUrl(firstNonBlank(
                env.get("GPUPOOL_COORDINATOR_URL"),
                yaml.coordinator != null ? yaml.coordinator.url : null,
                DEFAULT_COORDINATOR_URL
        ));

        ResolvedToken resolvedToken = resolveToken(cli, env, yaml);

        long reconnectInitialMs = firstNonNull(
                parseOptionalLong("GPUPOOL_RECONNECT_INITIAL_MS", env.get("GPUPOOL_RECONNECT_INITIAL_MS")),
                yaml.coordinator != null ? yaml.coordinator.reconnectInitialMs : null,
                DEFAULT_RECONNECT_INITIAL_MS
        );

        long reconnectMaxMs = firstNonNull(
                parseOptionalLong("GPUPOOL_RECONNECT_MAX_MS", env.get("GPUPOOL_RECONNECT_MAX_MS")),
                yaml.coordinator != null ? yaml.coordinator.reconnectMaxMs : null,
                DEFAULT_RECONNECT_MAX_MS
        );

        String runtimeType = firstNonBlank(
                cli.runtimeType(),
                env.get("GPUPOOL_RUNTIME_TYPE"),
                yaml.runtime != null ? yaml.runtime.type : null,
                DEFAULT_RUNTIME_TYPE
        ).toLowerCase(Locale.ROOT);

        String defaultRuntimeUrl = switch (runtimeType) {
            case "openai_compat" -> DEFAULT_OPENAI_URL;
            case "docker" -> DEFAULT_DOCKER_URL;
            default -> DEFAULT_OLLAMA_URL;
        };

        String runtimeUrl = firstNonBlank(
                cli.runtimeUrl(),
                env.get("GPUPOOL_RUNTIME_URL"),
                yaml.runtime != null ? yaml.runtime.url : null,
                defaultRuntimeUrl
        );

        String runtimeApiKey = firstNonBlank(
                env.get("GPUPOOL_RUNTIME_API_KEY"),
                yaml.runtime != null ? yaml.runtime.apiKey : null
        );

        int runtimeTimeoutSeconds = firstNonNull(
                parseOptionalInt("GPUPOOL_RUNTIME_TIMEOUT_SECONDS", env.get("GPUPOOL_RUNTIME_TIMEOUT_SECONDS")),
                yaml.runtime != null ? yaml.runtime.timeoutSeconds : null,
                DEFAULT_RUNTIME_TIMEOUT_SECONDS
        );

        String hardwareProbe = firstNonBlank(
                cli.hardwareProbe(),
                env.get("GPUPOOL_HARDWARE_PROBE"),
                yaml.hardware != null ? yaml.hardware.probe : null,
                DEFAULT_HARDWARE_PROBE
        ).toLowerCase(Locale.ROOT);

        List<AgentConfig.ModelMapping> models = new ArrayList<>();
        if (yaml.models != null) {
            for (RawModelMapping m : yaml.models) {
                if (m != null) {
                    models.add(new AgentConfig.ModelMapping(
                            m.runtimeRef != null ? m.runtimeRef.trim() : null,
                            m.canonicalId != null ? m.canonicalId.trim() : null
                    ));
                }
            }
        }

        Integer envHeartbeat = firstNonNull(
                parseOptionalInt("GPUPOOL_HEARTBEAT_INTERVAL_SECONDS", env.get("GPUPOOL_HEARTBEAT_INTERVAL_SECONDS")),
                parseOptionalInt("GPUPOOL_HEARTBEAT_INTERVAL", env.get("GPUPOOL_HEARTBEAT_INTERVAL"))
        );
        int heartbeatIntervalSeconds = firstNonNull(
                cli.heartbeatIntervalSeconds(),
                envHeartbeat,
                yaml.heartbeat != null ? yaml.heartbeat.intervalSeconds : null,
                DEFAULT_HEARTBEAT_INTERVAL_SECONDS
        );

        String cliLogLevel = cli.logLevel() != null
                ? cli.logLevel()
                : (cli.debug() ? "debug" : null);
        String logLevel = firstNonBlank(
                cliLogLevel,
                env.get("GPUPOOL_LOG_LEVEL"),
                yaml.logging != null ? yaml.logging.level : null,
                DEFAULT_LOG_LEVEL
        ).toLowerCase(Locale.ROOT);

        return new AgentConfig(
                new AgentConfig.NodeConfig(nodeName, maxConcurrency),
                new AgentConfig.CoordinatorConfig(
                        coordinatorUrl,
                        resolvedToken.token(),
                        resolvedToken.source(),
                        reconnectInitialMs,
                        reconnectMaxMs
                ),
                new AgentConfig.RuntimeConfig(runtimeType, runtimeUrl, runtimeApiKey, runtimeTimeoutSeconds),
                new AgentConfig.HardwareConfig(hardwareProbe),
                List.copyOf(models),
                new AgentConfig.HeartbeatConfig(heartbeatIntervalSeconds),
                new AgentConfig.LoggingConfig(logLevel)
        );
    }

    private record ResolvedToken(String token, AgentConfig.TokenSource source) {}

    private static ResolvedToken resolveToken(CliArgs cli, Map<String, String> env, RawYamlConfig yaml) {
        if (notBlank(cli.tokenFile())) {
            return new ResolvedToken(readSecretFile(cli.tokenFile(), "--token-file"), AgentConfig.TokenSource.CLI_FILE);
        }
        String envToken = env.get("GPUPOOL_TOKEN");
        if (notBlank(envToken)) {
            return new ResolvedToken(envToken.trim(), AgentConfig.TokenSource.ENV);
        }
        String envTokenFile = env.get("GPUPOOL_TOKEN_FILE");
        if (notBlank(envTokenFile)) {
            return new ResolvedToken(readSecretFile(envTokenFile, "GPUPOOL_TOKEN_FILE"), AgentConfig.TokenSource.ENV_FILE);
        }
        if (yaml.coordinator != null) {
            if (notBlank(yaml.coordinator.token)) {
                return new ResolvedToken(yaml.coordinator.token.trim(), AgentConfig.TokenSource.YAML);
            }
            if (notBlank(yaml.coordinator.tokenFile)) {
                return new ResolvedToken(
                        readSecretFile(yaml.coordinator.tokenFile, "coordinator.token_file"),
                        AgentConfig.TokenSource.YAML_FILE
                );
            }
        }
        return new ResolvedToken(null, AgentConfig.TokenSource.NONE);
    }

    private static String readSecretFile(String rawPath, String sourceName) {
        Path path = Path.of(rawPath.trim());
        if (!Files.exists(path)) {
            throw new ConfigException("token file from " + sourceName + " does not exist: " + path);
        }
        if (!Files.isRegularFile(path)) {
            throw new ConfigException("token file from " + sourceName + " is not a regular file: " + path);
        }
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                throw new ConfigException("token file from " + sourceName + " is empty: " + path);
            }
            return content;
        } catch (IOException e) {
            throw new ConfigException("failed to read token file " + path + ": " + e.getMessage(), e);
        }
    }

    private static RawYamlConfig loadYaml(Path path) {
        if (!Files.exists(path)) {
            throw new ConfigException("config file not found: " + path);
        }
        if (!Files.isRegularFile(path)) {
            throw new ConfigException("config path is not a file: " + path);
        }
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8);
            if (content.isBlank()) {
                return new RawYamlConfig();
            }
            RawYamlConfig parsed = YAML_MAPPER.readValue(content, RawYamlConfig.class);
            return parsed != null ? parsed : new RawYamlConfig();
        } catch (IOException e) {
            throw new ConfigException("failed to parse config file " + path + ": " + e.getMessage(), e);
        }
    }

    private static String defaultNodeName() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (notBlank(host)) {
                return host;
            }
        } catch (Exception ignored) {
        }
        return "node-agent";
    }

    private static Integer parseOptionalInt(String name, String raw) {
        if (!notBlank(raw)) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("invalid integer for " + name + ": '" + raw + "'");
        }
    }

    private static Long parseOptionalLong(String name, String raw) {
        if (!notBlank(raw)) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("invalid integer for " + name + ": '" + raw + "'");
        }
    }

    private static String loadBuildDefaultCoordinatorUrl() {
        String raw = FALLBACK_COORDINATOR_URL;
        try (InputStream in = ConfigLoader.class.getResourceAsStream("/agent-build.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String configured = props.getProperty("coordinator.default.url");
                if (notBlank(configured) && !configured.trim().startsWith("${")) {
                    raw = configured.trim();
                }
            }
        } catch (IOException ignored) {
        }
        return normalizeCoordinatorUrl(raw);
    }

    public static String normalizeCoordinatorUrl(String raw) {
        if (!notBlank(raw)) {
            return raw;
        }
        String trimmed = raw.trim();
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null || uri.getHost() == null || uri.getHost().isBlank()) {
                return trimmed;
            }
            String normalizedScheme;
            if ("https".equalsIgnoreCase(scheme)) {
                normalizedScheme = "wss";
            } else if ("http".equalsIgnoreCase(scheme)) {
                normalizedScheme = "ws";
            } else if ("wss".equalsIgnoreCase(scheme) || "ws".equalsIgnoreCase(scheme)) {
                normalizedScheme = scheme.toLowerCase(Locale.ROOT);
            } else {
                return trimmed;
            }
            String path = uri.getRawPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                path = "/ws";
            }
            return new URI(
                    normalizedScheme,
                    uri.getRawUserInfo(),
                    uri.getHost(),
                    uri.getPort(),
                    path,
                    uri.getRawQuery(),
                    uri.getRawFragment()
            ).toString();
        } catch (URISyntaxException e) {
            return trimmed;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (notBlank(v)) {
                return v.trim();
            }
        }
        return null;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawYamlConfig {
        public RawNode node;
        public RawCoordinator coordinator;
        public RawRuntime runtime;
        public RawHardware hardware;
        public List<RawModelMapping> models;
        public RawHeartbeat heartbeat;
        public RawLogging logging;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawNode {
        public String name;
        @JsonProperty("max_concurrency")
        public Integer maxConcurrency;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawCoordinator {
        public String url;
        public String token;
        @JsonProperty("token_file")
        public String tokenFile;
        @JsonProperty("reconnect_initial_ms")
        public Long reconnectInitialMs;
        @JsonProperty("reconnect_max_ms")
        public Long reconnectMaxMs;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawRuntime {
        public String type;
        public String url;
        @JsonProperty("api_key")
        public String apiKey;
        @JsonProperty("timeout_seconds")
        public Integer timeoutSeconds;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawHardware {
        public String probe;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawModelMapping {
        @JsonProperty("runtime_ref")
        public String runtimeRef;
        @JsonProperty("canonical_id")
        public String canonicalId;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawHeartbeat {
        @JsonProperty("interval_seconds")
        public Integer intervalSeconds;
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    static final class RawLogging {
        public String level;
    }
}
