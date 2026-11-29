package com.tango.nodeagent.config;

import java.util.List;

public record AgentConfig(
        NodeConfig node,
        CoordinatorConfig coordinator,
        RuntimeConfig runtime,
        HardwareConfig hardware,
        List<ModelMapping> models,
        HeartbeatConfig heartbeat,
        LoggingConfig logging
) {
    public record NodeConfig(
            String name,
            int maxConcurrency
    ) {}

    public enum TokenSource {
        NONE,
        YAML,
        YAML_FILE,
        ENV,
        ENV_FILE,
        CLI_FILE
    }

    public record CoordinatorConfig(
            String url,
            String token,
            TokenSource tokenSource,
            long reconnectInitialMs,
            long reconnectMaxMs
    ) {
        @Override
        public String toString() {
            return "CoordinatorConfig[url=" + url
                    + ", token=" + (token == null || token.isBlank() ? "<empty>" : "***")
                    + ", tokenSource=" + tokenSource
                    + ", reconnectInitialMs=" + reconnectInitialMs
                    + ", reconnectMaxMs=" + reconnectMaxMs + "]";
        }
    }

    public record RuntimeConfig(
            String type,
            String url,
            String apiKey,
            int timeoutSeconds
    ) {
        @Override
        public String toString() {
            return "RuntimeConfig[type=" + type
                    + ", url=" + url
                    + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<none>" : "***")
                    + ", timeoutSeconds=" + timeoutSeconds + "]";
        }
    }

    public record HardwareConfig(
            String probe
    ) {}

    public record ModelMapping(
            String runtimeRef,
            String canonicalId
    ) {}

    public record HeartbeatConfig(
            int intervalSeconds
    ) {}

    public record LoggingConfig(
            String level
    ) {}
}
