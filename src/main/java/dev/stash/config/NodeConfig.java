package dev.stash.config;

import java.nio.file.Path;

/**
 * The {@code node:} section of the yaml: who this node is and where it keeps data.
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
}
