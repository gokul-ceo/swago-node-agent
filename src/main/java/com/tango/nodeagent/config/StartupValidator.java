package com.tango.nodeagent.config;

import com.tango.nodeagent.ports.HardwareProbe;
import com.tango.nodeagent.ports.RuntimeAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.Set;

public final class StartupValidator {
    private static final Logger LOG = LoggerFactory.getLogger(StartupValidator.class);

    private static final Set<String> VALID_RUNTIME_TYPES = Set.of("ollama", "openai_compat", "docker", "auto");
    private static final Set<String> VALID_HARDWARE_PROBES = Set.of("auto", "nvidia", "cpu");
    private static final Set<String> VALID_LOG_LEVELS = Set.of("off", "trace", "debug", "info", "warn", "error");

    private StartupValidator() {}

    public static void validateStaticConfig(AgentConfig config) {
        if (config.node().name() == null || config.node().name().isBlank()) {
            throw new ConfigException("node.name must not be empty");
        }
        if (config.node().maxConcurrency() <= 0) {
            throw new ConfigException("node.max_concurrency must be > 0 (got " + config.node().maxConcurrency() + ")");
        }

        validateWebSocketUrl("coordinator.url", config.coordinator().url());

        if (config.coordinator().token() == null || config.coordinator().token().isBlank()) {
            throw new ConfigException(
                    "coordinator token is missing - set GPUPOOL_TOKEN env var or pass --token-file <path>");
        }
        if (config.coordinator().tokenSource() == AgentConfig.TokenSource.YAML) {
            LOG.warn("Coordinator token was loaded from YAML config; prefer GPUPOOL_TOKEN env var or a chmod 600 token file");
        }
        if (config.coordinator().reconnectInitialMs() <= 0 || config.coordinator().reconnectMaxMs() < config.coordinator().reconnectInitialMs()) {
            throw new ConfigException("coordinator reconnect backoff bounds are invalid (initial="
                    + config.coordinator().reconnectInitialMs() + "ms, max=" + config.coordinator().reconnectMaxMs() + "ms)");
        }

        String runtimeType = config.runtime().type();
        if (!VALID_RUNTIME_TYPES.contains(runtimeType)) {
            throw new ConfigException("invalid runtime.type '" + runtimeType
                    + "' - expected one of: ollama, openai_compat, docker, auto");
        }
        if (!"docker".equals(runtimeType) && !"auto".equals(runtimeType)) {
            validateHttpUrl("runtime.url", config.runtime().url());
        }
        if (config.runtime().timeoutSeconds() <= 0) {
            throw new ConfigException("runtime.timeout_seconds must be > 0 (got " + config.runtime().timeoutSeconds() + ")");
        }

        if (!VALID_HARDWARE_PROBES.contains(config.hardware().probe())) {
            throw new ConfigException("invalid hardware.probe '" + config.hardware().probe()
                    + "' - expected one of: auto, nvidia, cpu");
        }

        if (config.heartbeat().intervalSeconds() <= 0) {
            throw new ConfigException("heartbeat.interval_seconds must be > 0 (got "
                    + config.heartbeat().intervalSeconds() + ")");
        }

        if (!VALID_LOG_LEVELS.contains(config.logging().level())) {
            throw new ConfigException("invalid logging.level '" + config.logging().level()
                    + "' - expected one of: off, trace, debug, info, warn, error");
        }

        Set<String> seenCanonical = new HashSet<>();
        for (AgentConfig.ModelMapping mapping : config.models()) {
            if (mapping.runtimeRef() == null || mapping.runtimeRef().isBlank()) {
                throw new ConfigException("models entry is missing runtime_ref");
            }
            if (mapping.canonicalId() == null || mapping.canonicalId().isBlank()) {
                throw new ConfigException("models entry for '" + mapping.runtimeRef() + "' is missing canonical_id");
            }
            if (!seenCanonical.add(mapping.canonicalId())) {
                throw new ConfigException("duplicate canonical_id in models config: '" + mapping.canonicalId() + "'");
            }
        }
    }

    public static void validateDependencies(HardwareProbe hardwareProbe, RuntimeAdapter runtimeAdapter) {
        try {
            HardwareProbe.StaticFacts facts = hardwareProbe.probeStatic();
            hardwareProbe.probeDynamic();
            LOG.info("Hardware probe '{}' OK (cpuCores={}, gpus={})",
                    hardwareProbe.name(), facts.cpuCores(), facts.gpus().size());
        } catch (HardwareProbe.ProbeException e) {
            throw new ConfigException("hardware probe '" + hardwareProbe.name() + "' failed - " + e.getMessage(), e);
        }

        try {
            runtimeAdapter.healthCheck();
            LOG.info("Runtime '{}' reachable at {}", runtimeAdapter.type(), runtimeAdapter.baseUrl());
        } catch (RuntimeAdapter.RuntimeAdapterException e) {
            throw new ConfigException(e.getMessage(), e);
        }
    }

    private static void validateWebSocketUrl(String field, String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ConfigException(field + " is required (e.g. wss://coordinator.example.com/ws)");
        }
        URI uri = parseUri(field, rawUrl);
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("ws") && !scheme.equalsIgnoreCase("wss"))) {
            throw new ConfigException(field + " must use ws:// or wss:// scheme (got '" + rawUrl + "')");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ConfigException(field + " must include a host (got '" + rawUrl + "')");
        }
        if ("ws".equalsIgnoreCase(scheme) && !isLoopbackHost(uri.getHost())) {
            LOG.warn("Coordinator URL '{}' uses unencrypted ws:// on a non-loopback host; prefer wss:// in production so API keys are encrypted in transit", rawUrl);
        }
    }

    private static boolean isLoopbackHost(String host) {
        String lower = host.toLowerCase(java.util.Locale.ROOT);
        return "localhost".equals(lower) || "127.0.0.1".equals(lower) || "::1".equals(lower) || "[::1]".equals(lower);
    }

    private static void validateHttpUrl(String field, String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ConfigException(field + " is required");
        }
        URI uri = parseUri(field, rawUrl);
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new ConfigException(field + " must use http:// or https:// scheme (got '" + rawUrl + "')");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ConfigException(field + " must include a host (got '" + rawUrl + "')");
        }
    }

    private static URI parseUri(String field, String rawUrl) {
        try {
            return new URI(rawUrl);
        } catch (URISyntaxException e) {
            throw new ConfigException("invalid URL for " + field + " ('" + rawUrl + "'): " + e.getReason(), e);
        }
    }
}
