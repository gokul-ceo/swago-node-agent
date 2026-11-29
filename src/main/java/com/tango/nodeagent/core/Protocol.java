package com.tango.nodeagent.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tango.nodeagent.ports.RuntimeAdapter;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class Protocol {

    public static final int VERSION = 1;

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private Protocol() {}

    public static String encode(Envelope envelope) {
        try {
            return MAPPER.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to serialize protocol message: " + e.getMessage(), e);
        }
    }

    public static Envelope envelope(String type, String id, Object payload) {
        JsonNode payloadNode = payload != null ? MAPPER.valueToTree(payload) : MAPPER.createObjectNode();
        return new Envelope(VERSION, type, id != null ? id : UUID.randomUUID().toString(), Instant.now(), payloadNode);
    }

    public static Envelope envelope(String type, Object payload) {
        return envelope(type, UUID.randomUUID().toString(), payload);
    }

    public static Envelope decode(String json) throws JsonProcessingException {
        return MAPPER.readValue(json, Envelope.class);
    }

    public static <T> T decodePayload(Envelope envelope, Class<T> payloadType) throws JsonProcessingException {
        JsonNode node = envelope.payload() != null ? envelope.payload() : MAPPER.createObjectNode();
        return MAPPER.treeToValue(node, payloadType);
    }

    @FunctionalInterface
    public interface MessageSender {
        boolean send(Envelope message);
    }

    public record Envelope(
            int v,
            String type,
            String id,
            Instant ts,
            JsonNode payload
    ) {}

    public record Capabilities(
            boolean streaming,
            @JsonProperty("dynamic_model_loading") boolean dynamicModelLoading,
            @JsonProperty("reports_loaded_models") boolean reportsLoadedModels,
            @JsonProperty("supports_cancellation") boolean supportsCancellation,
            @JsonProperty("reports_timings") boolean reportsTimings
    ) {}

    public record Hardware(
            String accelerator,
            @JsonProperty("gpu_model") String gpuModel,
            @JsonProperty("vram_total_mb") int vramTotalMb,
            @JsonProperty("system_ram_mb") int systemRamMb,
            @JsonProperty("cpu_cores") int cpuCores
    ) {}

    public record ModelInfo(
            @JsonProperty("canonical_id") String canonicalId,
            @JsonProperty("runtime_ref") String runtimeRef,
            @JsonProperty("size_bytes") Long sizeBytes,
            boolean runnable,
            Map<String, Object> meta
    ) {}

    public record HelloPayload(
            @JsonProperty("agent_version") String agentVersion,
            @JsonProperty("node_name") String nodeName,
            @JsonProperty("runtime_type") String runtimeType,
            Capabilities capabilities,
            Hardware hardware,
            @JsonProperty("max_concurrency") int maxConcurrency,
            List<ModelInfo> models
    ) {}

    public record HelloAckPayload(
            @JsonProperty("node_id") String nodeId,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("workspace_id") String workspaceId,
            @JsonProperty("heartbeat_interval_s") int heartbeatIntervalS,
            @JsonProperty("min_agent_version") String minAgentVersion
    ) {}

    public record HeartbeatPayload(
            @JsonProperty("active_requests") int activeRequests,
            @JsonProperty("free_vram_mb") int freeVramMb,
            @JsonProperty("gpu_util_pct") int gpuUtilPct,
            @JsonProperty("temp_c") int tempC,
            @JsonProperty("loaded_models") List<String> loadedModels,
            String state
    ) {}

    public record RunPayload(
            @JsonProperty("request_id") String requestId,
            String model,
            List<RuntimeAdapter.ChatMessage> messages,
            Map<String, Object> params,
            @JsonProperty("deadline_ms") Long deadlineMs
    ) {}

    public record ChunkPayload(
            int seq,
            String text
    ) {}

    public record Usage(
            @JsonProperty("tokens_in") Integer tokensIn,
            @JsonInclude(JsonInclude.Include.ALWAYS)
            @JsonProperty("tokens_out") Integer tokensOut
    ) {}

    public record Timings(
            @JsonProperty("load_ms") long loadMs,
            @JsonProperty("prompt_eval_ms") long promptEvalMs,
            @JsonProperty("generate_ms") long generateMs
    ) {}

    public record DonePayload(
            @JsonProperty("finish_reason") String finishReason,
            Usage usage,
            Timings timings
    ) {}

    public record RejectPayload(
            String reason
    ) {}

    public record ErrorPayload(
            String kind,
            String message,
            boolean retryable
    ) {}

    public record ModelsUpdatePayload(
            List<ModelInfo> added,
            List<String> removed
    ) {}

    public record DrainPayload(
            @JsonProperty("disconnect_when_idle") boolean disconnectWhenIdle
    ) {}
}
