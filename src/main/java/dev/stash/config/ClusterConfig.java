package dev.stash.config;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The optional {@code cluster:} section of the yaml: the static list of 6 nodes that form one erasure set.
 * When absent from {@link StashConfig}, the node runs in single-node (6 local folders) mode.
 */
public record ClusterConfig(List<PeerConfig> nodes) {

    public static final int CLUSTER_SIZE = 6;

    public ClusterConfig {
        if (nodes == null || nodes.size() != CLUSTER_SIZE) {
            throw new IllegalArgumentException("cluster.nodes must contain exactly " + CLUSTER_SIZE + " nodes");
        }
        Set<String> ids = new HashSet<>();
        Set<String> endpoints = new HashSet<>();
        for (PeerConfig peer : nodes) {
            if (peer == null) {
                throw new IllegalArgumentException("cluster.nodes must not contain null entries");
            }
            if (!ids.add(peer.id())) {
                throw new IllegalArgumentException("duplicate cluster node id: " + peer.id());
            }
            if (peer.internalPort() > 0) {
                String endpoint = peer.host() + ":" + peer.internalPort();
                if (!endpoints.add(endpoint)) {
                    throw new IllegalArgumentException("duplicate cluster internal endpoint: " + endpoint);
                }
            }
        }
        nodes = List.copyOf(nodes);
    }

    /** Returns this node's entry in {@code nodes}, or throws if {@code nodeId} is not a cluster member. */
    public PeerConfig self(String nodeId) {
        for (PeerConfig peer : nodes) {
            if (peer.id().equals(nodeId)) {
                return peer;
            }
        }
        throw new IllegalArgumentException("node.id '" + nodeId + "' is not listed in cluster.nodes");
    }
}
