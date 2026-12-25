package dev.stash.cluster;

import dev.stash.config.ClusterConfig;
import dev.stash.config.PeerConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic shard placement across the 6 cluster nodes.
 * For each {@code (bucket, key)}, the canonical node list is rotated by {@code hash(bucket + "/" + key) mod 6},
 * so data shards (0..3) and parity shards (4..5) spread evenly across all nodes instead of always landing on
 * the same machines.
 */
public final class Placement {

    private final List<PeerConfig> nodes;

    public Placement(ClusterConfig cluster) {
        if (cluster == null) {
            throw new IllegalArgumentException("cluster config is required");
        }
        this.nodes = cluster.nodes();
    }

    /** Returns the 6 peers ordered by shard index: positions 0..3 hold data shards, 4..5 hold parity shards. */
    public List<PeerConfig> forObject(String bucket, String key) {
        int start = startOffset(bucket, key);
        int size = nodes.size();
        List<PeerConfig> ordered = new ArrayList<>(size);
        for (int shard = 0; shard < size; shard++) {
            ordered.add(nodes.get((start + shard) % size));
        }
        return List.copyOf(ordered);
    }

    /** Returns which shard index (0..5) {@code nodeId} owns for {@code (bucket, key)}. */
    public int shardIndexFor(String bucket, String key, String nodeId) {
        int start = startOffset(bucket, key);
        int size = nodes.size();
        for (int shard = 0; shard < size; shard++) {
            if (nodes.get((start + shard) % size).id().equals(nodeId)) {
                return shard;
            }
        }
        throw new IllegalArgumentException("unknown cluster node id: " + nodeId);
    }

    private int startOffset(String bucket, String key) {
        if (bucket == null || key == null) {
            throw new IllegalArgumentException("bucket and key are required");
        }
        return Math.floorMod((bucket + "/" + key).hashCode(), nodes.size());
    }
}
