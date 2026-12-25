package dev.stash.config;

/**
 * One member of the 6-node cluster as reached over the horizontal internal channel.
 * {@code internalPort} is dedicated to peer-to-peer shard RPCs and is never exposed through HAProxy.
 */
public record PeerConfig(String id, String host, int internalPort) {

    public PeerConfig {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("cluster node id is required");
        }
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("cluster node host is required for " + id);
        }
        if (internalPort < 0 || internalPort > 65535) {
            throw new IllegalArgumentException("cluster node internalPort must be 0-65535, got " + internalPort);
        }
    }
}
