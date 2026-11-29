package com.tango.nodeagent.hardware;

import com.tango.nodeagent.ports.HardwareProbe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class NvidiaProbe implements HardwareProbe {

    @FunctionalInterface
    public interface CommandRunner {
        String run(List<String> command) throws ProbeException;
    }

    private static final long COMMAND_TIMEOUT_SECONDS = 5L;
    private static final long MIB_TO_BYTES = 1024L * 1024L;

    private static final List<String> STATIC_QUERY = List.of(
            "nvidia-smi",
            "--query-gpu=index,name,uuid,memory.total,driver_version",
            "--format=csv,noheader,nounits"
    );

    private static final List<String> DYNAMIC_QUERY = List.of(
            "nvidia-smi",
            "--query-gpu=index,memory.used,memory.free,utilization.gpu,temperature.gpu",
            "--format=csv,noheader,nounits"
    );

    private final CommandRunner runner;

    public NvidiaProbe() {
        this(NvidiaProbe::runProcess);
    }

    public NvidiaProbe(CommandRunner runner) {
        this.runner = runner;
    }

    @Override
    public String name() {
        return "nvidia";
    }

    public boolean isAvailable() {
        try {
            StaticFacts facts = probeStatic();
            return !facts.gpus().isEmpty();
        } catch (ProbeException e) {
            return false;
        }
    }

    @Override
    public StaticFacts probeStatic() throws ProbeException {
        String output = runner.run(STATIC_QUERY);
        List<GpuStaticInfo> gpus = parseStaticCsv(output);
        if (gpus.isEmpty()) {
            throw new ProbeException("nvidia-smi returned no GPUs");
        }
        return new StaticFacts(
                "nvidia",
                System.getProperty("os.name", "unknown"),
                System.getProperty("os.arch", "unknown"),
                Runtime.getRuntime().availableProcessors(),
                CpuOnlyProbe.readTotalSystemMemoryBytes(),
                gpus
        );
    }

    @Override
    public DynamicMetrics probeDynamic() throws ProbeException {
        String output = runner.run(DYNAMIC_QUERY);
        List<GpuDynamicMetrics> gpus = parseDynamicCsv(output);
        return new DynamicMetrics(
                CpuOnlyProbe.readCpuLoadPercent(),
                CpuOnlyProbe.readFreeSystemMemoryBytes(),
                gpus
        );
    }

    static List<GpuStaticInfo> parseStaticCsv(String csv) throws ProbeException {
        List<GpuStaticInfo> result = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            return result;
        }
        for (String rawLine : csv.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split(",");
            if (parts.length < 5) {
                throw new ProbeException("unexpected nvidia-smi static output line: '" + line + "'");
            }
            int index = parseInt(parts[0], "gpu index");
            String name = parts[1].trim();
            String uuid = parts[2].trim();
            long totalVramBytes = parseLong(parts[3], "memory.total") * MIB_TO_BYTES;
            String driverVersion = parts[4].trim();
            result.add(new GpuStaticInfo(index, name, uuid, totalVramBytes, driverVersion));
        }
        return List.copyOf(result);
    }

    static List<GpuDynamicMetrics> parseDynamicCsv(String csv) throws ProbeException {
        List<GpuDynamicMetrics> result = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            return result;
        }
        for (String rawLine : csv.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split(",");
            if (parts.length < 5) {
                throw new ProbeException("unexpected nvidia-smi dynamic output line: '" + line + "'");
            }
            int index = parseInt(parts[0], "gpu index");
            long usedBytes = parseLongOrDefault(parts[1], 0L) * MIB_TO_BYTES;
            long freeBytes = parseLongOrDefault(parts[2], 0L) * MIB_TO_BYTES;
            int utilization = parseIntOrDefault(parts[3], -1);
            int temperature = parseIntOrDefault(parts[4], -1);
            result.add(new GpuDynamicMetrics(index, usedBytes, freeBytes, utilization, temperature));
        }
        return List.copyOf(result);
    }

    private static int parseInt(String raw, String field) throws ProbeException {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ProbeException("invalid integer for " + field + ": '" + raw + "'", e);
        }
    }

    private static long parseLong(String raw, String field) throws ProbeException {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new ProbeException("invalid long for " + field + ": '" + raw + "'", e);
        }
    }

    private static int parseIntOrDefault(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLongOrDefault(String raw, long fallback) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String runProcess(List<String> command) throws ProbeException {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            process = pb.start();
            final Process started = process;
            CompletableFuture<String> outputFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(started.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            });
            boolean finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new ProbeException("nvidia-smi timed out after " + COMMAND_TIMEOUT_SECONDS + "s");
            }
            String output = outputFuture.get(1, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new ProbeException("nvidia-smi exited with code " + process.exitValue()
                        + (output.isBlank() ? "" : ": " + output.trim()));
            }
            return output;
        } catch (IOException e) {
            throw new ProbeException("failed to execute nvidia-smi (is the NVIDIA driver installed?): " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProbeException("interrupted while running nvidia-smi", e);
        } catch (Exception e) {
            throw new ProbeException("failed to read nvidia-smi output: " + e.getMessage(), e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
