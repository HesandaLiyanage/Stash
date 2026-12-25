package dev.stash.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The whole yaml file. Each top-level section is its own record.
 * {@code cluster} is optional: null means single-node mode (6 local folders), present means 6-node cluster mode.
 */
public record StashConfig(NodeConfig node, HttpConfig http, ClusterConfig cluster) {

    public StashConfig {
        if (node == null) {
            throw new IllegalArgumentException("node section is required");
        }
        if (http == null) {
            throw new IllegalArgumentException("http section is required");
        }
        if (cluster != null) {
            PeerConfig self = cluster.self(node.id());
            if (node.port() > 0 && self.internalPort() > 0 && node.port() == self.internalPort()) {
                throw new IllegalArgumentException(
                        "node.port (" + node.port() + ") must differ from internalPort (" + self.internalPort() + ")");
            }
        }
    }

    /** Single-node configuration (no cluster section). */
    public StashConfig(NodeConfig node, HttpConfig http) {
        this(node, http, null);
    }

    private record SingleNodeYaml(NodeConfig node, HttpConfig http) {
    }

    public static StashConfig load(Path yamlFile) throws IOException {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        // Every key is required: a missing key (or section) fails at startup with its name in the message.
        // Without this, a missing "port" would silently become 0 (the int default).
        yaml.enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
        yaml.enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
        // Unknown keys (typos like "prot") also fail; that is Jackson's default.
        JsonNode root = yaml.readTree(yamlFile.toFile());
        if (root == null || !root.isObject()) {
            throw new IOException("Config file is empty or not a YAML mapping: " + yamlFile);
        }
        if (root.has("cluster")) {
            return yaml.treeToValue(root, StashConfig.class);
        }
        SingleNodeYaml single = yaml.treeToValue(root, SingleNodeYaml.class);
        return new StashConfig(single.node(), single.http());
    }
}
