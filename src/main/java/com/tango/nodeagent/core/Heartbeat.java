package com.tango.nodeagent.core;

import com.tango.nodeagent.ports.HardwareProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

public final class Heartbeat implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Heartbeat.class);

    private volatile int intervalSeconds;
    private final HardwareProbe hardwareProbe;
    private final IntSupplier activeRequestsSupplier;
    private final Supplier<List<String>> loadedModelsSupplier;
    private final Supplier<String> stateSupplier;
    private final BooleanSupplier connectedSupplier;
    private final Protocol.MessageSender sender;

    private final ScheduledExecutorService scheduler;
    private volatile ScheduledFuture<?> task;

    public Heartbeat(
            int intervalSeconds,
            HardwareProbe hardwareProbe,
            IntSupplier activeRequestsSupplier,
            Supplier<List<String>> loadedModelsSupplier,
            Supplier<String> stateSupplier,
            BooleanSupplier connectedSupplier,
            Protocol.MessageSender sender
    ) {
        this.intervalSeconds = Math.max(1, intervalSeconds);
        this.hardwareProbe = hardwareProbe;
        this.activeRequestsSupplier = activeRequestsSupplier;
        this.loadedModelsSupplier = loadedModelsSupplier;
        this.stateSupplier = stateSupplier;
        this.connectedSupplier = connectedSupplier;
        this.sender = sender;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "node-heartbeat");
            t.setDaemon(true);
            return t;
        });
    }

    public synchronized void start() {
        if (task != null) {
            return;
        }
        schedule(intervalSeconds);
    }

    public synchronized void startOrUpdate(int newIntervalSeconds) {
        int clamped = Math.max(1, newIntervalSeconds);
        if (task != null && clamped == intervalSeconds) {
            return;
        }
        if (task != null) {
            task.cancel(false);
        }
        this.intervalSeconds = clamped;
        schedule(clamped);
    }

    private void schedule(int seconds) {
        task = scheduler.scheduleAtFixedRate(this::tickSafe, seconds, seconds, TimeUnit.SECONDS);
        LOG.info("Heartbeat scheduler active (interval={}s)", seconds);
    }

    public boolean sendOnce() {
        if (!connectedSupplier.getAsBoolean()) {
            return false;
        }
        HardwareProbe.DynamicMetrics metrics;
        try {
            metrics = hardwareProbe.probeDynamic();
        } catch (HardwareProbe.ProbeException e) {
            LOG.warn("Dynamic hardware probe failed during heartbeat: {}", e.getMessage());
            return false;
        }

        int freeVramMb = 0;
        int gpuUtilPct = (int) Math.round(metrics.cpuLoadPercent());
        int tempC = 0;
        if (metrics.gpus() != null && !metrics.gpus().isEmpty()) {
            HardwareProbe.GpuDynamicMetrics gpu = metrics.gpus().getFirst();
            freeVramMb = (int) Math.max(0L, gpu.freeVramBytes() / (1024L * 1024L));
            gpuUtilPct = gpu.utilizationPercent();
            tempC = gpu.temperatureCelsius();
        }

        int active = activeRequestsSupplier.getAsInt();
        List<String> loadedModels = loadedModelsSupplier != null ? loadedModelsSupplier.get() : List.of();
        String state = stateSupplier != null ? stateSupplier.get() : "SERVING";

        Protocol.HeartbeatPayload payload = new Protocol.HeartbeatPayload(
                active,
                freeVramMb,
                gpuUtilPct,
                tempC,
                loadedModels,
                state
        );
        boolean sent = sender.send(Protocol.envelope("heartbeat", payload));
        LOG.debug("Sent heartbeat (active={}, freeVramMb={}, state={})", active, freeVramMb, state);
        return sent;
    }

    private void tickSafe() {
        try {
            sendOnce();
        } catch (Exception e) {
            LOG.warn("Unexpected error during heartbeat tick: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        ScheduledFuture<?> current = task;
        if (current != null) {
            current.cancel(false);
        }
        scheduler.shutdownNow();
    }
}
