package com.tango.nodeagent.hardware;

import com.tango.nodeagent.ports.HardwareProbe;

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.util.List;

public final class CpuOnlyProbe implements HardwareProbe {

    @Override
    public String name() {
        return "cpu";
    }

    @Override
    public StaticFacts probeStatic() {
        String osName = System.getProperty("os.name", "unknown");
        String osArch = System.getProperty("os.arch", "unknown");
        int cpuCores = Runtime.getRuntime().availableProcessors();
        long totalMemory = readTotalSystemMemoryBytes();
        return new StaticFacts("cpu", osName, osArch, cpuCores, totalMemory, List.of());
    }

    @Override
    public DynamicMetrics probeDynamic() {
        double cpuLoadPercent = readCpuLoadPercent();
        long freeMemory = readFreeSystemMemoryBytes();
        return new DynamicMetrics(cpuLoadPercent, freeMemory, List.of());
    }

    static long readTotalSystemMemoryBytes() {
        OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        if (bean instanceof com.sun.management.OperatingSystemMXBean sunBean) {
            long total = sunBean.getTotalMemorySize();
            if (total > 0) {
                return total;
            }
        }
        return Runtime.getRuntime().maxMemory();
    }

    static long readFreeSystemMemoryBytes() {
        OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        if (bean instanceof com.sun.management.OperatingSystemMXBean sunBean) {
            long free = sunBean.getFreeMemorySize();
            if (free >= 0) {
                return free;
            }
        }
        return Runtime.getRuntime().freeMemory();
    }

    static double readCpuLoadPercent() {
        OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        if (bean instanceof com.sun.management.OperatingSystemMXBean sunBean) {
            double load = sunBean.getCpuLoad();
            if (load >= 0.0 && !Double.isNaN(load)) {
                return Math.round(load * 1000.0) / 10.0;
            }
        }
        return -1.0;
    }
}
