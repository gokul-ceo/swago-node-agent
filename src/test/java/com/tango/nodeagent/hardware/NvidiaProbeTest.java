package com.tango.nodeagent.hardware;

import com.tango.nodeagent.ports.HardwareProbe;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NvidiaProbeTest {

    @Test
    void parsesMultiGpuStaticAndDynamicMetrics() throws Exception {
        NvidiaProbe probe = new NvidiaProbe(cmd -> {
            String query = String.join(" ", cmd);
            if (query.contains("memory.total")) {
                return """
                        0, NVIDIA GeForce RTX 4090, GPU-aaaa-1111, 24564, 560.35.03
                        1, NVIDIA RTX A6000, GPU-bbbb-2222, 49140, 560.35.03
                        """;
            }
            return """
                    0, 4096, 20468, 37, 54
                    1, 1024, 48116, 12, 42
                    """;
        });

        HardwareProbe.StaticFacts facts = probe.probeStatic();
        assertEquals("nvidia", facts.probeType());
        assertEquals(2, facts.gpus().size());
        assertEquals("NVIDIA GeForce RTX 4090", facts.gpus().get(0).name());
        assertEquals(24564L * 1024 * 1024, facts.gpus().get(0).totalVramBytes());
        assertEquals("560.35.03", facts.gpus().get(1).driverVersion());

        HardwareProbe.DynamicMetrics dyn = probe.probeDynamic();
        assertEquals(2, dyn.gpus().size());
        assertEquals(37, dyn.gpus().get(0).utilizationPercent());
        assertEquals(54, dyn.gpus().get(0).temperatureCelsius());
        assertEquals(48116L * 1024 * 1024, dyn.gpus().get(1).freeVramBytes());
    }

    @Test
    void failsWhenNvidiaSmiReturnsNoGpus() {
        NvidiaProbe probe = new NvidiaProbe(cmd -> "   \n");
        assertThrows(HardwareProbe.ProbeException.class, probe::probeStatic);
    }

    @Test
    void cpuOnlyProbeReturnsValidHostFacts() {
        CpuOnlyProbe probe = new CpuOnlyProbe();
        HardwareProbe.StaticFacts facts = probe.probeStatic();
        HardwareProbe.DynamicMetrics dyn = probe.probeDynamic();

        assertEquals("cpu", facts.probeType());
        assertTrue(facts.cpuCores() >= 1);
        assertTrue(facts.totalSystemMemoryBytes() > 0);
        assertTrue(facts.gpus().isEmpty());
        assertTrue(dyn.gpus().isEmpty());
    }
}
