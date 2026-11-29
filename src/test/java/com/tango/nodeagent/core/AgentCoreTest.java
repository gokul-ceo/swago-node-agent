package com.tango.nodeagent.core;

import com.tango.nodeagent.config.AgentConfig;
import com.tango.nodeagent.hardware.CpuOnlyProbe;
import com.tango.nodeagent.ports.RuntimeAdapter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AgentCoreTest {

    private static RuntimeAdapter stubAdapter(List<RuntimeAdapter.RuntimeModel> models) {
        return new RuntimeAdapter() {
            @Override
            public String type() { return "ollama"; }
            @Override
            public String baseUrl() { return "http://127.0.0.1:11434"; }
            @Override
            public void healthCheck() {}
            @Override
            public List<RuntimeModel> listModels() { return models; }
            @Override
            public InferenceOutput infer(InferenceInput input, Consumer<String> chunkConsumer, CancellationToken cancelToken) {
                String prompt = input.messages().isEmpty() ? "" : input.messages().getLast().content();
                String[] parts = prompt.split("(?<=\\s)");
                for (String p : parts) {
                    if (chunkConsumer != null) {
                        chunkConsumer.accept(p);
                    }
                }
                return new InferenceOutput(prompt, parts.length, parts.length, "stop");
            }
        };
    }

    @Test
    void protocolRoundTripsEnvelopeMessages() throws Exception {
        Protocol.RunPayload run = new Protocol.RunPayload(
                "req-1",
                "llama-3.2-3b-instruct-q4",
                List.of(new RuntimeAdapter.ChatMessage("user", "ping")),
                Map.of("temperature", 0.7, "max_tokens", 128),
                60000L
        );
        Protocol.Envelope env = Protocol.envelope("run", "att-1", run);
        String json = Protocol.encode(env);
        assertTrue(json.contains("\"v\":1"));
        assertTrue(json.contains("\"type\":\"run\""));
        assertTrue(json.contains("\"id\":\"att-1\""));

        Protocol.Envelope decoded = Protocol.decode(json);
        assertEquals(1, decoded.v());
        assertEquals("run", decoded.type());
        assertEquals("att-1", decoded.id());
        Protocol.RunPayload decodedPayload = Protocol.decodePayload(decoded, Protocol.RunPayload.class);
        assertEquals("req-1", decodedPayload.requestId());
    }

    @Test
    void registrarBuildsHelloAndResolvesCanonicalId() throws Exception {
        AgentConfig config = new AgentConfig(
                new AgentConfig.NodeConfig("gpu-node-1", 2),
                new AgentConfig.CoordinatorConfig("wss://coord.example.com/ws", "tok", AgentConfig.TokenSource.ENV, 1000, 30000),
                new AgentConfig.RuntimeConfig("ollama", "http://127.0.0.1:11434", null, 30),
                new AgentConfig.HardwareConfig("cpu"),
                List.of(new AgentConfig.ModelMapping("llama3.2:3b", "llama-3.2-3b-instruct-q4")),
                new AgentConfig.HeartbeatConfig(5),
                new AgentConfig.LoggingConfig("info")
        );

        RuntimeAdapter adapter = stubAdapter(List.of(new RuntimeAdapter.RuntimeModel("llama3.2:3b", 1234L)));
        List<Protocol.Envelope> sent = new CopyOnWriteArrayList<>();

        Registrar registrar = new Registrar(config, new CpuOnlyProbe(), adapter, msg -> {
            sent.add(msg);
            return true;
        });

        Protocol.Envelope env = registrar.register();
        assertEquals(1, sent.size());
        assertEquals("hello", env.type());
        Protocol.HelloPayload hello = Protocol.decodePayload(env, Protocol.HelloPayload.class);
        assertEquals("gpu-node-1", hello.nodeName());
        assertEquals(1, hello.models().size());
        assertEquals("llama-3.2-3b-instruct-q4", hello.models().getFirst().canonicalId());
        assertEquals("llama3.2:3b", registrar.resolveRuntimeRef("llama-3.2-3b-instruct-q4"));
    }

    @Test
    void heartbeatReportsTelemetryAndState() throws Exception {
        List<Protocol.Envelope> sent = new CopyOnWriteArrayList<>();
        try (Heartbeat hb = new Heartbeat(
                5,
                new CpuOnlyProbe(),
                () -> 1,
                () -> List.of("llama-3.2-3b-instruct-q4"),
                () -> "SERVING",
                () -> true,
                msg -> {
                    sent.add(msg);
                    return true;
                }
        )) {
            assertTrue(hb.sendOnce());
            assertEquals(1, sent.size());
            assertEquals("heartbeat", sent.getFirst().type());
            Protocol.HeartbeatPayload payload = Protocol.decodePayload(sent.getFirst(), Protocol.HeartbeatPayload.class);
            assertEquals(1, payload.activeRequests());
            assertEquals("SERVING", payload.state());
            assertEquals(List.of("llama-3.2-3b-instruct-q4"), payload.loadedModels());
        }
    }

    @Test
    void executorEnforcesConcurrencyLimitRejectsBusyAndSupportsCancellation() throws Exception {
        CountDownLatch startedFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch finishedFirst = new CountDownLatch(1);

        RuntimeAdapter blockingAdapter = new RuntimeAdapter() {
            @Override
            public String type() { return "ollama"; }
            @Override
            public String baseUrl() { return "http://127.0.0.1:11434"; }
            @Override
            public void healthCheck() {}
            @Override
            public List<RuntimeModel> listModels() { return List.of(new RuntimeModel("m1", 100L)); }
            @Override
            public InferenceOutput infer(InferenceInput input, Consumer<String> chunkConsumer, CancellationToken cancelToken) throws InterruptedException {
                startedFirst.countDown();
                releaseFirst.await(5, TimeUnit.SECONDS);
                if (cancelToken.isCancelled()) {
                    throw new InterruptedException("cancelled");
                }
                return new InferenceOutput("done", 1, 1, "stop");
            }
        };

        List<Protocol.Envelope> sent = new CopyOnWriteArrayList<>();
        try (Executor executor = new Executor(
                1,
                blockingAdapter,
                m -> m,
                msg -> {
                    sent.add(msg);
                    if ("done".equals(msg.type()) && "att-1".equals(msg.id())) {
                        finishedFirst.countDown();
                    }
                    return true;
                }
        )) {
            executor.submit("att-1", new Protocol.RunPayload("req-1", "m1", List.of(new RuntimeAdapter.ChatMessage("user", "hi")), Map.of(), 60000L));
            assertTrue(startedFirst.await(2, TimeUnit.SECONDS));

            executor.submit("att-2", new Protocol.RunPayload("req-2", "m1", List.of(new RuntimeAdapter.ChatMessage("user", "hi")), Map.of(), 60000L));
            boolean rejectedBusy = sent.stream()
                    .filter(e -> "reject".equals(e.type()) && "att-2".equals(e.id()))
                    .anyMatch(e -> "BUSY".equals(e.payload().path("reason").asText()));
            assertTrue(rejectedBusy);

            assertTrue(executor.cancel("att-1"));
            assertTrue(finishedFirst.await(2, TimeUnit.SECONDS));

            Protocol.Envelope cancelDone = sent.stream()
                    .filter(e -> "done".equals(e.type()) && "att-1".equals(e.id()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("cancelled", cancelDone.payload().path("finish_reason").asText());
            assertTrue(cancelDone.payload().path("usage").path("tokens_out").isNull());
        }
    }

    @Test
    void executorStreamsChunksAndDone() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        List<Protocol.Envelope> sent = new CopyOnWriteArrayList<>();

        try (Executor executor = new Executor(
                2,
                stubAdapter(List.of(new RuntimeAdapter.RuntimeModel("qwen2.5:1.5b", 10L))),
                m -> m,
                msg -> {
                    sent.add(msg);
                    if ("done".equals(msg.type())) {
                        done.countDown();
                    }
                    return true;
                }
        )) {
            executor.submit("att-stream", new Protocol.RunPayload("req-stream", "qwen2.5:1.5b", List.of(new RuntimeAdapter.ChatMessage("user", "hello world")), Map.of(), 60000L));
            assertTrue(done.await(3, TimeUnit.SECONDS));

            List<Protocol.Envelope> chunks = sent.stream().filter(e -> "chunk".equals(e.type())).toList();
            assertEquals(2, chunks.size());
            StringBuilder combined = new StringBuilder();
            for (int i = 0; i < chunks.size(); i++) {
                assertEquals(i, chunks.get(i).payload().path("seq").asInt());
                combined.append(chunks.get(i).payload().path("text").asText());
            }
            assertEquals("hello world", combined.toString());

            Protocol.Envelope doneEnv = sent.stream().filter(e -> "done".equals(e.type())).findFirst().orElseThrow();
            assertEquals("stop", doneEnv.payload().path("finish_reason").asText());
        }
    }
}
