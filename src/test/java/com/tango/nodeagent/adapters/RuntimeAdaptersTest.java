package com.tango.nodeagent.adapters;

import com.sun.net.httpserver.HttpServer;
import com.tango.nodeagent.ports.RuntimeAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeAdaptersTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void ollamaAdapterHealthListModelsAndStreamingChat() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tags", exchange -> {
            byte[] resp = """
                    {"models":[{"name":"llama3.2:3b","size":2019393189}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/api/chat", exchange -> {
            byte[] ndjson = (
                    "{\"message\":{\"role\":\"assistant\",\"content\":\"Hello \"},\"done\":false}\n"
                            + "{\"message\":{\"role\":\"assistant\",\"content\":\"world!\"},\"done\":true,"
                            + "\"prompt_eval_count\":7,\"eval_count\":2,\"done_reason\":\"stop\"}\n"
            ).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ndjson.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ndjson);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        OllamaAdapter adapter = new OllamaAdapter(baseUrl, 30);

        assertDoesNotThrow(adapter::healthCheck);
        List<RuntimeAdapter.RuntimeModel> models = adapter.listModels();
        assertEquals(1, models.size());
        assertEquals("llama3.2:3b", models.getFirst().runtimeRef());

        List<String> chunks = new ArrayList<>();
        RuntimeAdapter.InferenceOutput out = adapter.infer(
                new RuntimeAdapter.InferenceInput(
                        "req-1",
                        "llama3.2:3b",
                        List.of(new RuntimeAdapter.ChatMessage("user", "hi")),
                        null,
                        true,
                        64,
                        0.2,
                        null
                ),
                chunks::add,
                RuntimeAdapter.CancellationToken.NONE
        );

        assertEquals(List.of("Hello ", "world!"), chunks);
        assertEquals("Hello world!", out.content());
        assertEquals(7, out.promptTokens());
        assertEquals(2, out.completionTokens());
        assertEquals("stop", out.finishReason());
    }

    @Test
    void openAiCompatAdapterSendsBearerAndParsesSseStream() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] resp = "{\"data\":[{\"id\":\"qwen2.5-7b\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] sse = (
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Hi \"},\"finish_reason\":null}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{\"content\":\"there\"},\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}\n\n"
                            + "data: [DONE]\n\n"
            ).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, sse.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sse);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        OpenAiCompatAdapter adapter = new OpenAiCompatAdapter(baseUrl, "sk-local-test", 30);

        assertDoesNotThrow(adapter::healthCheck);
        assertEquals("Bearer sk-local-test", seenAuth.get());
        assertEquals("qwen2.5-7b", adapter.listModels().getFirst().runtimeRef());

        List<String> chunks = new ArrayList<>();
        RuntimeAdapter.InferenceOutput out = adapter.infer(
                new RuntimeAdapter.InferenceInput(
                        "req-2",
                        "qwen2.5-7b",
                        List.of(),
                        "say hi",
                        true,
                        32,
                        0.0,
                        null
                ),
                chunks::add,
                RuntimeAdapter.CancellationToken.NONE
        );

        assertEquals(List.of("Hi ", "there"), chunks);
        assertEquals("Hi there", out.content());
        assertEquals(5, out.promptTokens());
        assertEquals(2, out.completionTokens());
    }

    @Test
    void dockerRuntimeAdapterDiscoversOllamaAndOpenAiContainersAndRoutesInference() throws Exception {
        HttpServer ollamaContainer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer vllmContainer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            ollamaContainer.createContext("/api/tags", exchange -> {
                byte[] resp = "{\"models\":[{\"name\":\"qwen2.5:1.5b\",\"size\":986061892}]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            ollamaContainer.createContext("/api/ps", exchange -> {
                byte[] resp = "{\"models\":[{\"name\":\"qwen2.5:1.5b\"}]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            ollamaContainer.createContext("/api/chat", exchange -> {
                byte[] ndjson = "{\"message\":{\"role\":\"assistant\",\"content\":\"from-ollama-docker\"},\"done\":true,\"prompt_eval_count\":4,\"eval_count\":3,\"done_reason\":\"stop\"}\n".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ndjson.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(ndjson);
                }
            });
            ollamaContainer.start();

            vllmContainer.createContext("/v1/models", exchange -> {
                byte[] resp = "{\"data\":[{\"id\":\"meta-llama/Llama-3.2-3B\"}]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            vllmContainer.createContext("/v1/chat/completions", exchange -> {
                byte[] sse = ("data: {\"choices\":[{\"delta\":{\"content\":\"from-vllm-docker\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":6,\"completion_tokens\":3}}\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, sse.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(sse);
                }
            });
            vllmContainer.start();

            int ollamaPort = ollamaContainer.getAddress().getPort();
            int vllmPort = vllmContainer.getAddress().getPort();

            assertEquals(List.of(11434), DockerRuntimeAdapter.parseHostPorts("0.0.0.0:11434->11434/tcp, [::]:11434->11434/tcp"));

            DockerRuntimeAdapter dockerAdapter = new DockerRuntimeAdapter(
                    null,
                    java.time.Duration.ofSeconds(30),
                    java.net.http.HttpClient.newHttpClient(),
                    new com.fasterxml.jackson.databind.ObjectMapper(),
                    () -> List.of(
                            new DockerRuntimeAdapter.ContainerInfo("c1", "ollama", "ollama/ollama", List.of(ollamaPort)),
                            new DockerRuntimeAdapter.ContainerInfo("c2", "vllm", "vllm/vllm-openai", List.of(vllmPort)),
                            new DockerRuntimeAdapter.ContainerInfo("c3", "pg", "postgres:16", List.of(5432))
                    )
            );

            assertDoesNotThrow(dockerAdapter::healthCheck);
            List<RuntimeAdapter.RuntimeModel> models = dockerAdapter.listModels();
            assertEquals(2, models.size());
            assertTrue(models.stream().anyMatch(m -> "qwen2.5:1.5b".equals(m.runtimeRef())));
            assertTrue(models.stream().anyMatch(m -> "meta-llama/Llama-3.2-3B".equals(m.runtimeRef())));

            List<String> loaded = dockerAdapter.listLoadedModels();
            assertTrue(loaded.contains("qwen2.5:1.5b"));
            assertTrue(loaded.contains("meta-llama/Llama-3.2-3B"));

            List<String> ollamaChunks = new ArrayList<>();
            RuntimeAdapter.InferenceOutput out1 = dockerAdapter.infer(
                    new RuntimeAdapter.InferenceInput("r1", "qwen2.5:1.5b", List.of(new RuntimeAdapter.ChatMessage("user", "hi")), null, true, 32, 0.1, null),
                    ollamaChunks::add,
                    RuntimeAdapter.CancellationToken.NONE
            );
            assertEquals("from-ollama-docker", out1.content());
            assertEquals(List.of("from-ollama-docker"), ollamaChunks);

            List<String> vllmChunks = new ArrayList<>();
            RuntimeAdapter.InferenceOutput out2 = dockerAdapter.infer(
                    new RuntimeAdapter.InferenceInput("r2", "meta-llama/Llama-3.2-3B", List.of(new RuntimeAdapter.ChatMessage("user", "hi")), null, true, 32, 0.1, null),
                    vllmChunks::add,
                    RuntimeAdapter.CancellationToken.NONE
            );
            assertEquals("from-vllm-docker", out2.content());
            assertEquals(List.of("from-vllm-docker"), vllmChunks);

            DockerRuntimeAdapter autoHostAndDocker = new DockerRuntimeAdapter(
                    "auto",
                    null,
                    java.time.Duration.ofSeconds(30),
                    java.net.http.HttpClient.newHttpClient(),
                    new com.fasterxml.jackson.databind.ObjectMapper(),
                    () -> List.of(new DockerRuntimeAdapter.ContainerInfo("c2", "vllm", "vllm/vllm-openai", List.of(vllmPort))),
                    List.of("http://127.0.0.1:" + ollamaPort),
                    true
            );
            assertDoesNotThrow(autoHostAndDocker::healthCheck);
            List<RuntimeAdapter.RuntimeModel> combined = autoHostAndDocker.listModels();
            assertEquals(2, combined.size());
            assertTrue(combined.stream().anyMatch(m -> "qwen2.5:1.5b".equals(m.runtimeRef())));
            assertTrue(combined.stream().anyMatch(m -> "meta-llama/Llama-3.2-3B".equals(m.runtimeRef())));

            DockerRuntimeAdapter autoWithoutDocker = new DockerRuntimeAdapter(
                    "auto",
                    null,
                    java.time.Duration.ofSeconds(30),
                    java.net.http.HttpClient.newHttpClient(),
                    new com.fasterxml.jackson.databind.ObjectMapper(),
                    () -> { throw new java.io.IOException("docker not installed"); },
                    List.of("http://127.0.0.1:" + ollamaPort),
                    true
            );
            assertDoesNotThrow(autoWithoutDocker::healthCheck);
            assertEquals(1, autoWithoutDocker.listModels().size());
            assertEquals("qwen2.5:1.5b", autoWithoutDocker.listModels().getFirst().runtimeRef());
        } finally {
            ollamaContainer.stop(0);
            vllmContainer.stop(0);
        }
    }
}
