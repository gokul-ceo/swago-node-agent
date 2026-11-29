package com.tango.nodeagent.adapters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tango.nodeagent.ports.RuntimeAdapter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DockerRuntimeAdapter implements RuntimeAdapter {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    private static final Pattern PORT_PATTERN = Pattern.compile("(?:[0-9a-fA-F.:\\[\\]]+):(\\d+)->(\\d+)/tcp");
    private static final Set<Integer> IGNORED_PORTS = Set.of(5432, 3306, 6379, 27017, 9200, 5672, 15672);

    @FunctionalInterface
    public interface ContainerLister {
        List<ContainerInfo> listRunning() throws IOException, InterruptedException;
    }

    public record ContainerInfo(String id, String name, String image, List<Integer> hostPorts) {}

    private final String adapterType;
    private final String apiKey;
    private final Duration inferenceTimeout;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final ContainerLister containerLister;
    private final List<String> hostUrls;
    private final boolean allowDockerUnavailable;
    private final Map<String, RuntimeAdapter> modelToAdapter = new ConcurrentHashMap<>();
    private volatile List<RuntimeAdapter> discoveredAdapters = List.of();
    private volatile long dockerRetryAfterMs = 0L;

    public DockerRuntimeAdapter(String apiKey, int timeoutSeconds) {
        this(
                "docker",
                apiKey,
                Duration.ofSeconds(timeoutSeconds),
                HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build(),
                new ObjectMapper(),
                DockerRuntimeAdapter::listDockerContainers,
                List.of(),
                false
        );
    }

    public static DockerRuntimeAdapter auto(String configuredRuntimeUrl, String apiKey, int timeoutSeconds) {
        Set<String> urls = new LinkedHashSet<>();
        if (configuredRuntimeUrl != null && !configuredRuntimeUrl.isBlank()
                && (configuredRuntimeUrl.startsWith("http://") || configuredRuntimeUrl.startsWith("https://"))) {
            urls.add(normalizeUrl(configuredRuntimeUrl));
        }
        urls.add("http://127.0.0.1:11434");
        urls.add("http://127.0.0.1:8000");
        return new DockerRuntimeAdapter(
                "auto",
                apiKey,
                Duration.ofSeconds(timeoutSeconds),
                HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build(),
                new ObjectMapper(),
                DockerRuntimeAdapter::listDockerContainers,
                List.copyOf(urls),
                true
        );
    }

    public DockerRuntimeAdapter(
            String apiKey,
            Duration inferenceTimeout,
            HttpClient httpClient,
            ObjectMapper mapper,
            ContainerLister containerLister
    ) {
        this("docker", apiKey, inferenceTimeout, httpClient, mapper, containerLister, List.of(), false);
    }

    public DockerRuntimeAdapter(
            String adapterType,
            String apiKey,
            Duration inferenceTimeout,
            HttpClient httpClient,
            ObjectMapper mapper,
            ContainerLister containerLister,
            List<String> hostUrls,
            boolean allowDockerUnavailable
    ) {
        this.adapterType = adapterType;
        this.apiKey = apiKey;
        this.inferenceTimeout = inferenceTimeout;
        this.httpClient = httpClient;
        this.mapper = mapper;
        this.containerLister = containerLister;
        this.hostUrls = hostUrls != null ? hostUrls.stream().map(DockerRuntimeAdapter::normalizeUrl).toList() : List.of();
        this.allowDockerUnavailable = allowDockerUnavailable;
    }

    @Override
    public String type() {
        return adapterType;
    }

    @Override
    public String baseUrl() {
        return "auto".equals(adapterType) ? "auto://host+docker" : "docker://local";
    }

    @Override
    public void healthCheck() throws RuntimeAdapterException {
        if (allowDockerUnavailable) {
            for (String url : hostUrls) {
                if (probeEndpoint(url) != null) {
                    return;
                }
            }
        }

        IOException dockerError = null;
        try {
            containerLister.listRunning();
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeAdapterException("interrupted while checking Docker daemon", e);
        } catch (IOException e) {
            dockerError = e;
        }

        if (!allowDockerUnavailable) {
            throw new RuntimeAdapterException("Docker daemon unreachable - is Docker running? (" + dockerError.getMessage() + ")", dockerError);
        }

        throw new RuntimeAdapterException("neither Docker nor any local model runtime is reachable at " + hostUrls, dockerError);
    }

    @Override
    public List<RuntimeModel> listModels() throws RuntimeAdapterException {
        Set<String> candidateUrls = new LinkedHashSet<>(hostUrls);

        if (!allowDockerUnavailable || System.currentTimeMillis() >= dockerRetryAfterMs) {
            try {
                List<ContainerInfo> containers = containerLister.listRunning();
                dockerRetryAfterMs = 0L;
                for (ContainerInfo c : containers) {
                    for (int hostPort : c.hostPorts()) {
                        if (!IGNORED_PORTS.contains(hostPort)) {
                            candidateUrls.add("http://127.0.0.1:" + hostPort);
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeAdapterException("interrupted while listing Docker containers", e);
            } catch (IOException e) {
                if (!allowDockerUnavailable) {
                    throw new RuntimeAdapterException("failed to list Docker containers: " + e.getMessage(), e);
                }
                dockerRetryAfterMs = System.currentTimeMillis() + 30_000L;
            }
        }

        List<RuntimeAdapter> activeAdapters = new ArrayList<>();
        Map<String, RuntimeModel> uniqueModels = new LinkedHashMap<>();
        Map<String, RuntimeAdapter> newRouting = new ConcurrentHashMap<>();

        for (String url : candidateUrls) {
            RuntimeAdapter adapter = probeEndpoint(url);
            if (adapter == null) {
                continue;
            }
            activeAdapters.add(adapter);
            try {
                for (RuntimeModel model : adapter.listModels()) {
                    if (!uniqueModels.containsKey(model.runtimeRef())) {
                        uniqueModels.put(model.runtimeRef(), model);
                        newRouting.put(model.runtimeRef(), adapter);
                    }
                }
            } catch (RuntimeAdapterException ignored) {
            }
        }

        this.discoveredAdapters = List.copyOf(activeAdapters);
        this.modelToAdapter.clear();
        this.modelToAdapter.putAll(newRouting);
        return List.copyOf(uniqueModels.values());
    }

    @Override
    public List<String> listLoadedModels() {
        Set<String> loaded = new LinkedHashSet<>();
        for (RuntimeAdapter adapter : discoveredAdapters) {
            loaded.addAll(adapter.listLoadedModels());
        }
        return List.copyOf(loaded);
    }

    @Override
    public InferenceOutput infer(
            InferenceInput input,
            Consumer<String> chunkConsumer,
            CancellationToken cancelToken
    ) throws RuntimeAdapterException, InterruptedException {
        RuntimeAdapter adapter = modelToAdapter.get(input.runtimeRef());
        if (adapter == null) {
            listModels();
            adapter = modelToAdapter.get(input.runtimeRef());
        }
        if (adapter == null) {
            throw new RuntimeAdapterException("no running host or Docker runtime serves model '" + input.runtimeRef() + "'");
        }
        return adapter.infer(input, chunkConsumer, cancelToken);
    }

    private RuntimeAdapter probeEndpoint(String url) {
        if (isOllamaEndpoint(url)) {
            return new OllamaAdapter(url, inferenceTimeout, httpClient, mapper);
        }
        if (isOpenAiCompatEndpoint(url)) {
            return new OpenAiCompatAdapter(url, apiKey, inferenceTimeout, httpClient, mapper);
        }
        return null;
    }

    private boolean isOllamaEndpoint(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url + "/api/tags"))
                    .timeout(PROBE_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonNode root = mapper.readTree(resp.body());
                return root != null && root.has("models") && root.get("models").isArray();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean isOpenAiCompatEndpoint(String url) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(url + "/v1/models"))
                    .timeout(PROBE_TIMEOUT)
                    .GET();
            if (apiKey != null && !apiKey.isBlank()) {
                b.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonNode root = mapper.readTree(resp.body());
                return root != null && root.has("data") && root.get("data").isArray();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
        return false;
    }

    public static List<ContainerInfo> listDockerContainers() throws IOException, InterruptedException {
        Process process = new ProcessBuilder("docker", "ps", "--format", "{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Ports}}")
                .redirectErrorStream(true)
                .start();
        CompletableFuture<List<String>> outputFuture = CompletableFuture.supplyAsync(() -> {
            List<String> collected = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isBlank()) {
                        collected.add(line);
                    }
                }
            } catch (IOException ignored) {
            }
            return collected;
        });
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("docker ps timed out");
            }
            List<String> lines = outputFuture.get(1, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new IOException("docker ps failed: " + String.join(" ", lines));
            }

            List<ContainerInfo> containers = new ArrayList<>();
            for (String line : lines) {
                String[] parts = line.split("\t", -1);
                if (parts.length < 4) {
                    continue;
                }
                List<Integer> ports = parseHostPorts(parts[3]);
                if (!ports.isEmpty()) {
                    containers.add(new ContainerInfo(parts[0].trim(), parts[1].trim(), parts[2].trim(), ports));
                }
            }
            return containers;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            process.destroyForcibly();
            throw new IOException("failed to read docker ps output", e);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static List<Integer> parseHostPorts(String portsSpec) {
        if (portsSpec == null || portsSpec.isBlank()) {
            return List.of();
        }
        Set<Integer> ports = new LinkedHashSet<>();
        Matcher matcher = PORT_PATTERN.matcher(portsSpec);
        while (matcher.find()) {
            try {
                ports.add(Integer.parseInt(matcher.group(1)));
            } catch (NumberFormatException ignored) {
            }
        }
        return List.copyOf(ports);
    }

    private static String normalizeUrl(String raw) {
        String result = raw.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        if (result.startsWith("http://localhost:")) {
            result = "http://127.0.0.1:" + result.substring("http://localhost:".length());
        } else if (result.equals("http://localhost")) {
            result = "http://127.0.0.1";
        }
        return result;
    }
}
