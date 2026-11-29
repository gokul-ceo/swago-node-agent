package com.tango.nodeagent.core;

import com.tango.nodeagent.config.AgentConfig;
import com.tango.nodeagent.ports.HardwareProbe;
import com.tango.nodeagent.ports.RuntimeAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class Registrar {

    private static final Logger LOG = LoggerFactory.getLogger(Registrar.class);
    public static final String AGENT_VERSION = "0.1.0";

    private final AgentConfig config;
    private final HardwareProbe hardwareProbe;
    private final RuntimeAdapter runtimeAdapter;
    private final Protocol.MessageSender sender;

    private final Map<String, String> runtimeToCanonical = new LinkedHashMap<>();
    private final Map<String, String> canonicalToRuntime = new ConcurrentHashMap<>();
    private final Map<String, Protocol.ModelInfo> lastAdvertised = new ConcurrentHashMap<>();
    private volatile boolean hasModels = false;

    public Registrar(
            AgentConfig config,
            HardwareProbe hardwareProbe,
            RuntimeAdapter runtimeAdapter,
            Protocol.MessageSender sender
    ) {
        this.config = config;
        this.hardwareProbe = hardwareProbe;
        this.runtimeAdapter = runtimeAdapter;
        this.sender = sender;

        for (AgentConfig.ModelMapping mapping : config.models()) {
            runtimeToCanonical.put(mapping.runtimeRef(), mapping.canonicalId());
            canonicalToRuntime.put(mapping.canonicalId(), mapping.runtimeRef());
        }
    }

    public Protocol.Envelope register() {
        HardwareProbe.StaticFacts facts;
        try {
            facts = hardwareProbe.probeStatic();
        } catch (HardwareProbe.ProbeException e) {
            LOG.error("Failed to probe static hardware during hello: {}", e.getMessage());
            throw new IllegalStateException("hardware probe failed during hello: " + e.getMessage(), e);
        }

        List<Protocol.ModelInfo> models = buildAdvertisedModels(facts);
        this.lastAdvertised.clear();
        for (Protocol.ModelInfo m : models) {
            this.lastAdvertised.put(m.canonicalId(), m);
        }
        this.hasModels = models.stream().anyMatch(Protocol.ModelInfo::runnable);
        Protocol.Hardware hardware = buildHardware(facts);
        Protocol.Capabilities capabilities = new Protocol.Capabilities(
                true,
                "ollama".equalsIgnoreCase(runtimeAdapter.type()),
                true,
                true,
                true
        );

        Protocol.HelloPayload payload = new Protocol.HelloPayload(
                AGENT_VERSION,
                config.node().name(),
                runtimeAdapter.type(),
                capabilities,
                hardware,
                config.node().maxConcurrency(),
                models
        );

        Protocol.Envelope message = Protocol.envelope("hello", payload);
        boolean sent = sender.send(message);
        if (sent) {
            LOG.info("Sent hello for node '{}' with {} model(s) (maxConcurrency={}, probe={})",
                    config.node().name(), models.size(), config.node().maxConcurrency(), facts.probeType());
        } else {
            LOG.warn("Failed to send hello for node '{}'", config.node().name());
        }
        return message;
    }

    public boolean hasModels() {
        return hasModels;
    }

    public void refreshModelsIfChanged() {
        List<RuntimeAdapter.RuntimeModel> discovered;
        try {
            discovered = runtimeAdapter.listModels();
        } catch (RuntimeAdapter.RuntimeAdapterException e) {
            return;
        }
        Map<String, Protocol.ModelInfo> current = new LinkedHashMap<>();
        for (RuntimeAdapter.RuntimeModel model : discovered) {
            String canonicalId = runtimeToCanonical.getOrDefault(model.runtimeRef(), model.runtimeRef());
            canonicalToRuntime.put(canonicalId, model.runtimeRef());
            current.put(canonicalId, new Protocol.ModelInfo(canonicalId, model.runtimeRef(), model.sizeBytes(), true, Map.of()));
        }
        List<Protocol.ModelInfo> added = new ArrayList<>();
        for (Map.Entry<String, Protocol.ModelInfo> entry : current.entrySet()) {
            if (!lastAdvertised.containsKey(entry.getKey())) {
                added.add(entry.getValue());
            }
        }
        List<String> removed = new ArrayList<>();
        for (String oldId : lastAdvertised.keySet()) {
            if (!current.containsKey(oldId)) {
                removed.add(oldId);
            }
        }
        if (!added.isEmpty() || !removed.isEmpty()) {
            lastAdvertised.clear();
            lastAdvertised.putAll(current);
            this.hasModels = current.values().stream().anyMatch(Protocol.ModelInfo::runnable);
            sender.send(Protocol.envelope("models_update", new Protocol.ModelsUpdatePayload(added, removed)));
            LOG.info("Sent models_update (added={}, removed={})", added.size(), removed.size());
        }
    }

    public String resolveRuntimeRef(String requestedModel) {
        if (requestedModel == null) {
            return null;
        }
        return canonicalToRuntime.getOrDefault(requestedModel, requestedModel);
    }

    public String resolveCanonicalId(String runtimeRef) {
        if (runtimeRef == null) {
            return null;
        }
        return runtimeToCanonical.getOrDefault(runtimeRef, runtimeRef);
    }

    private Protocol.Hardware buildHardware(HardwareProbe.StaticFacts facts) {
        int systemRamMb = (int) Math.max(0L, facts.totalSystemMemoryBytes() / (1024L * 1024L));
        if (facts.gpus() != null && !facts.gpus().isEmpty()) {
            HardwareProbe.GpuStaticInfo gpu = facts.gpus().getFirst();
            int vramMb = (int) Math.max(0L, gpu.totalVramBytes() / (1024L * 1024L));
            return new Protocol.Hardware("CUDA", gpu.name(), vramMb, systemRamMb, facts.cpuCores());
        }
        return new Protocol.Hardware("CPU", "CPU", 0, systemRamMb, facts.cpuCores());
    }

    private List<Protocol.ModelInfo> buildAdvertisedModels(HardwareProbe.StaticFacts facts) {
        List<RuntimeAdapter.RuntimeModel> discovered;
        try {
            discovered = runtimeAdapter.listModels();
        } catch (RuntimeAdapter.RuntimeAdapterException e) {
            LOG.warn("Could not list models from runtime during hello: {}", e.getMessage());
            discovered = List.of();
        }

        List<Protocol.ModelInfo> advertised = new ArrayList<>();
        for (RuntimeAdapter.RuntimeModel model : discovered) {
            String canonicalId = runtimeToCanonical.getOrDefault(model.runtimeRef(), model.runtimeRef());
            canonicalToRuntime.put(canonicalId, model.runtimeRef());
            advertised.add(new Protocol.ModelInfo(canonicalId, model.runtimeRef(), model.sizeBytes(), true, Map.of()));
        }
        return List.copyOf(advertised);
    }
}
