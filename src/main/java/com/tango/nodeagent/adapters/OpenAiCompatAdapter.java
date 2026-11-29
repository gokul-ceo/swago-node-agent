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

public final class OpenAiCompatAdapter implements RuntimeAdapter {

    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;
    private final String v1BaseUrl;
    private final String apiKey;
    private final Duration inferenceTimeout;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;

    public OpenAiCompatAdapter(String baseUrl, String apiKey, int timeoutSeconds) {
        this(
                baseUrl,
                apiKey,
                Duration.ofSeconds(timeoutSeconds),
                HttpClient.newBuilder().connectTimeout(HEALTH_TIMEOUT).build(),
                new ObjectMapper()
        );
    }

    public OpenAiCompatAdapter(
            String baseUrl,
            String apiKey,
            Duration inferenceTimeout,
            HttpClient httpClient,
            ObjectMapper mapper
    ) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.v1BaseUrl = this.baseUrl.endsWith("/v1") ? this.baseUrl : this.baseUrl + "/v1";
        this.apiKey = apiKey;
        this.inferenceTimeout = inferenceTimeout;
        this.httpClient = httpClient;
        this.mapper = mapper;
    }

    @Override
    public String type() {
        return "openai_compat";
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }

    @Override
    public void healthCheck() throws RuntimeAdapterException {
        HttpRequest request = requestBuilder(v1BaseUrl + "/models", HEALTH_TIMEOUT).GET().build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeAdapterException(
                        "runtime unreachable at " + baseUrl + " (HTTP " + response.statusCode()
                                + ") - is the OpenAI-compatible server running?");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeAdapterException("interrupted while checking OpenAI-compatible server at " + baseUrl, e);
        } catch (IOException e) {
            throw new RuntimeAdapterException(
                    "runtime unreachable at " + baseUrl + " - is the OpenAI-compatible server running?", e);
        }
    }

    @Override
    public List<RuntimeModel> listModels() throws RuntimeAdapterException {
        HttpRequest request = requestBuilder(v1BaseUrl + "/models", HEALTH_TIMEOUT).GET().build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeAdapterException("OpenAI-compat /models returned HTTP " + response.statusCode());
            }
            JsonNode root = mapper.readTree(response.body());
            JsonNode data = root.path("data");
            List<RuntimeModel> models = new ArrayList<>();
            if (data.isArray()) {
                for (JsonNode m : data) {
                    String id = m.path("id").asText(null);
                    if (id != null && !id.isBlank()) {
                        models.add(new RuntimeModel(id, null));
                    }
                }
            }
            return List.copyOf(models);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeAdapterException("interrupted while listing models", e);
        } catch (IOException e) {
            throw new RuntimeAdapterException("failed to list models from " + baseUrl + ": " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> listLoadedModels() {
        try {
            return listModels().stream().map(RuntimeModel::runtimeRef).toList();
        } catch (RuntimeAdapterException e) {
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

        ObjectNode body = mapper.createObjectNode();
        body.put("model", input.runtimeRef());
        body.put("stream", input.stream());
        if (input.stream()) {
            ObjectNode streamOpts = body.putObject("stream_options");
            streamOpts.put("include_usage", true);
        }

        ArrayNode messages = body.putArray("messages");
        if (input.messages() != null && !input.messages().isEmpty()) {
            for (ChatMessage m : input.messages()) {
                ObjectNode msgNode = messages.addObject();
                msgNode.put("role", m.role());
                msgNode.put("content", m.content());
            }
        } else {
            ObjectNode msgNode = messages.addObject();
            msgNode.put("role", "user");
            msgNode.put("content", input.prompt() != null ? input.prompt() : "");
        }

        if (input.maxTokens() != null) {
            body.put("max_tokens", input.maxTokens());
        }
        if (input.temperature() != null) {
            body.put("temperature", input.temperature());
        }
        if (input.parameters() != null) {
            input.parameters().forEach((k, v) -> {
                if (!body.has(k)) {
                    body.set(k, mapper.valueToTree(v));
                }
            });
        }

        try {
            String jsonBody = mapper.writeValueAsString(body);
            HttpRequest request = requestBuilder(v1BaseUrl + "/chat/completions", inferenceTimeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            InputStream stream = response.body();
            cancelToken.onCancel(() -> closeQuietly(stream));

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errBody = readAllQuietly(stream);
                throw new RuntimeAdapterException(
                        "OpenAI-compat /chat/completions failed (HTTP " + response.statusCode() + "): " + errBody);
            }

            if (input.stream()) {
                return readStreamingSse(stream, chunkConsumer, cancelToken);
            } else {
                return readNonStreamingJson(stream, cancelToken);
            }
        } catch (IOException e) {
            if (cancelToken.isCancelled()) {
                throw new InterruptedException("request cancelled");
            }
            throw new RuntimeAdapterException("OpenAI-compat inference request failed: " + e.getMessage(), e);
        }
    }

    private InferenceOutput readStreamingSse(
            InputStream stream,
            Consumer<String> chunkConsumer,
            CancellationToken cancelToken
    ) throws IOException, InterruptedException {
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
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(payload)) {
                    break;
                }
                JsonNode node = mapper.readTree(payload);
                JsonNode choices = node.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode first = choices.get(0);
                    String delta = first.path("delta").path("content").asText("");
                    if (!delta.isEmpty()) {
                        fullContent.append(delta);
                        if (chunkConsumer != null) {
                            chunkConsumer.accept(delta);
                        }
                    }
                    JsonNode fr = first.path("finish_reason");
                    if (!fr.isMissingNode() && !fr.isNull()) {
                        finishReason = fr.asText("stop");
                    }
                }
                JsonNode usage = node.path("usage");
                if (usage.isObject()) {
                    if (usage.has("prompt_tokens") && usage.get("prompt_tokens").isNumber()) {
                        promptTokens = usage.get("prompt_tokens").asInt();
                    }
                    if (usage.has("completion_tokens") && usage.get("completion_tokens").isNumber()) {
                        completionTokens = usage.get("completion_tokens").asInt();
                    }
                }
            }
        }
        return new InferenceOutput(fullContent.toString(), promptTokens, completionTokens, finishReason);
    }

    private InferenceOutput readNonStreamingJson(
            InputStream stream,
            CancellationToken cancelToken
    ) throws IOException, InterruptedException {
        if (cancelToken.isCancelled()) {
            throw new InterruptedException("request cancelled");
        }
        try (stream) {
            JsonNode root = mapper.readTree(stream);
            JsonNode choices = root.path("choices");
            String content = "";
            String finishReason = "stop";
            if (choices.isArray() && !choices.isEmpty()) {
                JsonNode first = choices.get(0);
                content = first.path("message").path("content").asText("");
                JsonNode fr = first.path("finish_reason");
                if (!fr.isMissingNode() && !fr.isNull()) {
                    finishReason = fr.asText("stop");
                }
            }
            JsonNode usage = root.path("usage");
            Integer promptTokens = usage.has("prompt_tokens") ? usage.get("prompt_tokens").asInt() : null;
            Integer completionTokens = usage.has("completion_tokens") ? usage.get("completion_tokens").asInt() : null;
            return new InferenceOutput(content, promptTokens, completionTokens, finishReason);
        }
    }

    private HttpRequest.Builder requestBuilder(String url, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout);
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return builder;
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
