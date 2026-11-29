package com.tango.nodeagent.ports;

import java.util.List;

public interface HardwareProbe {

    String name();

    StaticFacts probeStatic() throws ProbeException;

    DynamicMetrics probeDynamic() throws ProbeException;

    record StaticFacts(
            String probeType,
            String osName,
            String osArch,
            int cpuCores,
            long totalSystemMemoryBytes,
            List<GpuStaticInfo> gpus
    ) {}

    record GpuStaticInfo(
            int index,
            String name,
            String uuid,
            long totalVramBytes,
            String driverVersion
    ) {}

    record DynamicMetrics(
            double cpuLoadPercent,
            long freeSystemMemoryBytes,
            List<GpuDynamicMetrics> gpus
    ) {}

    record GpuDynamicMetrics(
            int index,
            long usedVramBytes,
            long freeVramBytes,
            int utilizationPercent,
            int temperatureCelsius
    ) {}

    class ProbeException extends Exception {
        public ProbeException(String message) {
            super(message);
        }

        public ProbeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
