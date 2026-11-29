package com.tango.nodeagent.adapters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tango.nodeagent.ports.RuntimeAdapter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class OllamaAdapter implements RuntimeAdapter {

    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;
    private final Duration inferenceTimeout;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;

    public OllamaAdapter(String baseUrl, int timeoutSeconds) {
        this(
                baseUrl,
                Duration.ofSeconds(timeoutSeconds),
                HttpClient.newBuilder().connectTimeout(HEALTH_TIMEOUT).build(),
                new ObjectMapper()
        );
    }

    public OllamaAdapter(String baseUrl, Duration inferenceTimeout, HttpClient httpClient, ObjectMapper mapper) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.inferenceTimeout = inferenceTimeout;
        this.httpClient = httpClient;
        this.mapper = mapper;
    }

    @Override
    public String type() {
        return "ollama";
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }

    @Override
    public void healthCheck() throws RuntimeAdapterException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/tags"))
                .timeout(HEALTH_TIMEOUT)
                .GET()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeAdapterException(
                        "runtime unreachable at " + baseUrl + " (HTTP " + response.statusCode() + ") - is Ollama running?");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeAdapterException("interrupted while checking Ollama at " + baseUrl, e);
        } catch (IOException e) {
            throw new RuntimeAdapterException("runtime unreachable at " + baseUrl + " - is Ollama running?", e);
        }
    }

    @Override
    public List<RuntimeModel> listModels() throws RuntimeAdapterException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/tags"))
                .timeout(HEALTH_TIMEOUT)
                .GET()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeAdapterException("Ollama /api/tags returned HTTP " + response.statusCode());
            }
            JsonNode root = mapper.readTree(response.body());
            JsonNode modelsNode = root.path("models");
            List<RuntimeModel> models = new ArrayList<>();
            if (modelsNode.isArray()) {
                for (JsonNode m : modelsNode) {
                    String name = m.path("name").asText(null);
                    if (name != null && !name.isBlank()) {
                        Long size = m.has("size") && m.get("size").isNumber() ? m.get("size").asLong() : null;
                        models.add(new RuntimeModel(name, size));
                    }
                }
            }
            return List.copyOf(models);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeAdapterException("interrupted while listing Ollama models", e);
        } catch (IOException e) {
            throw new RuntimeAdapterException("failed to list Ollama models from " + baseUrl + ": " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> listLoadedModels() {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/ps"))
                .timeout(HEALTH_TIMEOUT)
                .GET()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return List.of();
            }
            JsonNode root = mapper.readTree(response.body());
            JsonNode modelsNode = root.path("models");
            List<String> loaded = new ArrayList<>();
            if (modelsNode.isArray()) {
                for (JsonNode m : modelsNode) {
                    String name = m.path("name").asText(null);
                    if (name != null && !name.isBlank()) {
                        loaded.add(name);
                    }
                }
            }
            return List.copyOf(loaded);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public InferenceOutput infer(
            InferenceInput input,
            Consumer<String> chunkConsumer,
            CancellationToken cancelToken
    ) throws RuntimeAdapterException, InterruptedException {
        if (cancelToken.isCancelled()) {
            throw new InterruptedException("request cancelled before start");
        }

        boolean useChat = input.messages() != null && !input.messages().isEmpty();
        String endpoint = useChat ? "/api/chat" : "/api/generate";
        ObjectNode body = mapper.createObjectNode();
        body.put("model", input.runtimeRef());
        body.put("stream", input.stream());

        if (useChat) {
            ArrayNode msgs = body.putArray("messages");
            for (ChatMessage m : input.messages()) {
                ObjectNode msgNode = msgs.addObject();
                msgNode.put("role", m.role());
                msgNode.put("content", m.content());
            }
        } else {
            body.put("prompt", input.prompt() != null ? input.prompt() : "");
        }

        ObjectNode options = mapper.createObjectNode();
        if (input.temperature() != null) {
            options.put("temperature", input.temperature());
        }
        if (input.maxTokens() != null) {
            options.put("num_predict", input.maxTokens());
        }
        if (input.parameters() != null) {
            input.parameters().forEach((k, v) -> options.set(k, mapper.valueToTree(v)));
        }
        if (!options.isEmpty()) {
            body.set("options", options);
        }

        try {
            String jsonBody = mapper.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + endpoint))
                    .timeout(inferenceTimeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            InputStream stream = response.body();
            cancelToken.onCancel(() -> closeQuietly(stream));

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errBody = readAllQuietly(stream);
                throw new RuntimeAdapterException(
                        "Ollama " + endpoint + " failed (HTTP " + response.statusCode() + "): " + errBody);
            }

            StringBuilder fullContent = new StringBuilder();
            Integer promptTokens = null;
            Integer completionTokens = null;
            String finishReason = "stop";

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (cancelToken.isCancelled()) {
                        throw new InterruptedException("request cancelled");
                    }
                    if (line.isBlank()) {
                        continue;
                    }
                    JsonNode node = mapper.readTree(line);
                    if (node.has("error")) {
                        throw new RuntimeAdapterException("Ollama error: " + node.get("error").asText());
                    }

                    String delta = useChat
                            ? node.path("message").path("content").asText("")
                            : node.path("response").asText("");
                    if (!delta.isEmpty()) {
                        fullContent.append(delta);
                        if (input.stream() && chunkConsumer != null) {
                            chunkConsumer.accept(delta);
                        }
                    }

                    if (node.path("done").asBoolean(false)) {
                        if (node.has("prompt_eval_count")) {
                            promptTokens = node.get("prompt_eval_count").asInt();
                        }
                        if (node.has("eval_count")) {
                            completionTokens = node.get("eval_count").asInt();
                        }
                        if (node.has("done_reason") && !node.get("done_reason").isNull()) {
                            finishReason = node.get("done_reason").asText("stop");
                        }
                        break;
                    }
                }
            }

            if (cancelToken.isCancelled()) {
                throw new InterruptedException("request cancelled");
            }

            return new InferenceOutput(fullContent.toString(), promptTokens, completionTokens, finishReason);
        } catch (IOException e) {
            if (cancelToken.isCancelled()) {
                throw new InterruptedException("request cancelled");
            }
            throw new RuntimeAdapterException("Ollama inference request failed: " + e.getMessage(), e);
        }
    }

    private static String trimTrailingSlash(String url) {
        String result = url.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static void closeQuietly(InputStream is) {
        try {
            is.close();
        } catch (IOException ignored) {
        }
    }

    private static String readAllQuietly(InputStream is) {
        try (is) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "<unreadable body>";
        }
    }
}
