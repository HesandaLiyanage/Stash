package dev.stash.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Settings for one node, read from the {@code node:} section of node.yaml.
 * A record is an immutable data class: fields, constructor, getters, equals and toString are generated.
 */
public record NodeConfig(String id, int port, Path dataDir) {

    /** Compact constructor: runs on every construction, so an invalid config can never exist. */
    public NodeConfig {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("node.id is required");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("node.port must be 0-65535, got " + port);
        }
        if (dataDir == null) {
            throw new IllegalArgumentException("node.dataDir is required");
        }
    }

    public static NodeConfig load(Path yamlFile) throws IOException {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        // A missing key must fail. Without this, a missing "port" silently becomes 0 (int default).
        yaml.enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
        JsonNode root = yaml.readTree(yamlFile.toFile());
        JsonNode node = root == null ? null : root.get("node");
        if (node == null) {
            throw new IllegalArgumentException(yamlFile + ": missing top-level 'node:' section");
        }
        // Unknown keys (e.g. a typo like "prot") fail here instead of being silently ignored.
        return yaml.treeToValue(node, NodeConfig.class);
    }
}
