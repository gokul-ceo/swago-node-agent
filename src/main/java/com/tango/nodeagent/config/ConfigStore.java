package com.tango.nodeagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class ConfigStore {

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
    );

    private ConfigStore() {}

    public static Path defaultConfigPath() {
        return Path.of(System.getProperty("user.home"), ".swago-gpu-agent", "config.yaml");
    }

    public static Path saveAuthtoken(Path targetPath, String token, String nodeName, String runtimeType) {
        if (token == null || token.isBlank()) {
            throw new ConfigException("authtoken is required: swago-gpu-agent config add-authtoken <token>");
        }
        Path path = targetPath != null ? targetPath : defaultConfigPath();
        Map<String, Object> root = readExistingMap(path);

        Map<String, Object> coordinator = getOrCreateSection(root, "coordinator");
        coordinator.put("token", token.trim());

        if (nodeName != null && !nodeName.isBlank()) {
            Map<String, Object> node = getOrCreateSection(root, "node");
            node.put("name", nodeName.trim());
        }

        Map<String, Object> runtime = getOrCreateSection(root, "runtime");
        if (runtimeType != null && !runtimeType.isBlank()) {
            runtime.put("type", runtimeType.trim());
        } else if (!runtime.containsKey("type")) {
            runtime.put("type", "auto");
        }

        writeMap(path, root);
        return path;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readExistingMap(Path path) {
        if (!Files.exists(path)) {
            return new LinkedHashMap<>();
        }
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8);
            if (content.isBlank()) {
                return new LinkedHashMap<>();
            }
            Map<String, Object> parsed = YAML_MAPPER.readValue(content, LinkedHashMap.class);
            return parsed != null ? parsed : new LinkedHashMap<>();
        } catch (IOException e) {
            throw new ConfigException("failed to read existing config " + path + ": " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> getOrCreateSection(Map<String, Object> root, String key) {
        Object existing = root.get(key);
        if (existing instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            root.put(key, copy);
            return copy;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        root.put(key, created);
        return created;
    }

    private static void writeMap(Path path, Map<String, Object> root) {
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
                try {
                    Files.setPosixFilePermissions(parent, Set.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE
                    ));
                } catch (UnsupportedOperationException | IOException ignored) {
                }
            }
            Set<PosixFilePermission> ownerOnly = Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
            if (!Files.exists(path)) {
                try {
                    Files.createFile(path, PosixFilePermissions.asFileAttribute(ownerOnly));
                } catch (UnsupportedOperationException e) {
                    Files.createFile(path);
                }
            } else {
                try {
                    Files.setPosixFilePermissions(path, ownerOnly);
                } catch (UnsupportedOperationException | IOException ignored) {
                }
            }
            String yaml = YAML_MAPPER.writeValueAsString(root);
            Files.writeString(path, yaml, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.setPosixFilePermissions(path, ownerOnly);
            } catch (UnsupportedOperationException | IOException ignored) {
            }
        } catch (IOException e) {
            throw new ConfigException("failed to write config file " + path + ": " + e.getMessage(), e);
        }
    }
}
