package dev.stash.cluster;

import dev.stash.config.ClusterConfig;
import dev.stash.config.PeerConfig;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PlacementTest {

    private static final ClusterConfig CLUSTER = new ClusterConfig(List.of(
            new PeerConfig("a", "stash-a", 9001),
            new PeerConfig("b", "stash-b", 9001),
            new PeerConfig("c", "stash-c", 9001),
            new PeerConfig("d", "stash-d", 9001),
            new PeerConfig("e", "stash-e", 9001),
            new PeerConfig("f", "stash-f", 9001)));

    private final Placement placement = new Placement(CLUSTER);

    @Test
    void deterministicAndIncludesAllSixDistinctNodes() {
        List<PeerConfig> first = placement.forObject("photos", "cat.jpg");
        List<PeerConfig> second = placement.forObject("photos", "cat.jpg");

        assertEquals(first, second);
        assertEquals(6, first.size());
        assertEquals(6, new HashSet<>(first).size());
        for (int i = 0; i < 6; i++) {
            assertEquals(i, placement.shardIndexFor("photos", "cat.jpg", first.get(i).id()));
        }
    }

    @Test
    void rejectsUnknownNodeId() {
        assertThrows(IllegalArgumentException.class, () -> placement.shardIndexFor("photos", "cat.jpg", "z"));
    }

    @Test
    void spreadsShardZeroAndParityEvenlyAcrossAllNodes() {
        Map<String, Integer> shardZeroCount = new HashMap<>();
        Map<String, Integer> parityCount = new HashMap<>();
        int totalKeys = 6_000;

        for (int i = 0; i < totalKeys; i++) {
            List<PeerConfig> order = placement.forObject("bucket", "object-" + i);
            shardZeroCount.merge(order.get(0).id(), 1, Integer::sum);
            parityCount.merge(order.get(4).id(), 1, Integer::sum);
            parityCount.merge(order.get(5).id(), 1, Integer::sum);
        }

        // Expected: ~1,000 shard-0 assignments and ~2,000 parity assignments per node.
        for (PeerConfig peer : CLUSTER.nodes()) {
            int zeros = shardZeroCount.getOrDefault(peer.id(), 0);
            int parities = parityCount.getOrDefault(peer.id(), 0);
            assertTrue(zeros > 700 && zeros < 1300, "uneven shard-0 count for " + peer.id() + ": " + zeros);
            assertTrue(parities > 1500 && parities < 2500, "uneven parity count for " + peer.id() + ": " + parities);
        }
    }
}
