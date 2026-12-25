package dev.stash.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Loading and validating the yaml file. */
class NodeConfigTest {

    @TempDir
    Path tmp;

    private Path writeYaml(String content) throws Exception {
        Path yaml = tmp.resolve("node.yaml");
        Files.writeString(yaml, content);
        return yaml;
    }

    @Test
    void loadsConfigFromYaml() throws Exception {
        Path yaml = writeYaml("""
                node:
                  id: a
                  port: 9000
                  dataDir: ./data/a
                http:
                  idleTimeoutSeconds: 300
                  stopTimeoutSeconds: 8
                """);
        StashConfig config = StashConfig.load(yaml);
        assertEquals(new NodeConfig("a", 9000, Path.of("./data/a")), config.node());
        assertEquals(new HttpConfig(300, 8), config.http());
    }

    @Test
    void sampleConfigInRepoLoads() throws Exception {
        StashConfig config = StashConfig.load(Path.of("config/node.yaml"));
        assertEquals("a", config.node().id());
    }

    @Test
    void rejectsUnknownYamlKey() throws Exception {
        Path yaml = writeYaml("""
                node:
                  id: a
                  prot: 9000
                  dataDir: ./data/a
                http:
                  idleTimeoutSeconds: 300
                  stopTimeoutSeconds: 8
                """);
        assertThrows(Exception.class, () -> StashConfig.load(yaml));
    }

    @Test
    void rejectsMissingPort() throws Exception {
        Path yaml = writeYaml("""
                node:
                  id: a
                  dataDir: ./data/a
                http:
                  idleTimeoutSeconds: 300
                  stopTimeoutSeconds: 8
                """);
        Exception e = assertThrows(Exception.class, () -> StashConfig.load(yaml));
        assertTrue(e.getMessage().contains("port"), e.getMessage());
    }

    @Test
    void rejectsMissingHttpSection() throws Exception {
        Path yaml = writeYaml("""
                node:
                  id: a
                  port: 9000
                  dataDir: ./data/a
                """);
        Exception e = assertThrows(Exception.class, () -> StashConfig.load(yaml));
        assertTrue(e.getMessage().contains("http"), e.getMessage());
    }

    @Test
    void rejectsBadValues() {
        assertThrows(IllegalArgumentException.class, () -> new NodeConfig("a", 70000, Path.of("d")));
        assertThrows(IllegalArgumentException.class, () -> new HttpConfig(0, 8));
        assertThrows(IllegalArgumentException.class, () -> new HttpConfig(300, -1));
        assertThrows(IllegalArgumentException.class, () -> new PeerConfig("", "host", 9001));
        assertThrows(IllegalArgumentException.class, () -> new PeerConfig("a", " ", 9001));
        assertThrows(IllegalArgumentException.class, () -> new PeerConfig("a", "host", 70000));
    }

    @Test
    void loadsClusterConfigFromYaml() throws Exception {
        Path yaml = writeYaml("""
                node:
                  id: c
                  port: 9000
                  dataDir: /data
                http:
                  idleTimeoutSeconds: 300
                  stopTimeoutSeconds: 8
                cluster:
                  nodes:
                    - { id: a, host: stash-a, internalPort: 9001 }
                    - { id: b, host: stash-b, internalPort: 9001 }
                    - { id: c, host: stash-c, internalPort: 9001 }
                    - { id: d, host: stash-d, internalPort: 9001 }
                    - { id: e, host: stash-e, internalPort: 9001 }
                    - { id: f, host: stash-f, internalPort: 9001 }
                """);
        StashConfig config = StashConfig.load(yaml);
        assertNotNull(config.cluster());
        assertEquals(6, config.cluster().nodes().size());
        assertEquals(new PeerConfig("c", "stash-c", 9001), config.cluster().self("c"));
    }

    @Test
    void deployConfigsInRepoLoad() throws Exception {
        for (String id : java.util.List.of("a", "b", "c", "d", "e", "f")) {
            StashConfig config = StashConfig.load(Path.of("deploy/config/node-" + id + ".yaml"));
            assertEquals(id, config.node().id());
            assertNotNull(config.cluster(), "deploy config for " + id + " must declare cluster");
            assertEquals("stash-" + id, config.cluster().self(id).host());
            assertEquals(9001, config.cluster().self(id).internalPort());
        }
    }

    @Test
    void rejectsInvalidClusterConfigs() {
        var validPeers = java.util.List.of(
                new PeerConfig("a", "stash-a", 9001),
                new PeerConfig("b", "stash-b", 9001),
                new PeerConfig("c", "stash-c", 9001),
                new PeerConfig("d", "stash-d", 9001),
                new PeerConfig("e", "stash-e", 9001),
                new PeerConfig("f", "stash-f", 9001));
        ClusterConfig validCluster = new ClusterConfig(validPeers);

        // Wrong node count (5 or 7)
        assertThrows(IllegalArgumentException.class, () -> new ClusterConfig(validPeers.subList(0, 5)));
        var seven = new java.util.ArrayList<>(validPeers);
        seven.add(new PeerConfig("g", "stash-g", 9001));
        assertThrows(IllegalArgumentException.class, () -> new ClusterConfig(seven));

        // Duplicate node ID
        var dupId = new java.util.ArrayList<>(validPeers);
        dupId.set(5, new PeerConfig("a", "stash-f", 9001));
        assertThrows(IllegalArgumentException.class, () -> new ClusterConfig(dupId));

        // Duplicate internal endpoint
        var dupEndpoint = new java.util.ArrayList<>(validPeers);
        dupEndpoint.set(5, new PeerConfig("f", "stash-a", 9001));
        assertThrows(IllegalArgumentException.class, () -> new ClusterConfig(dupEndpoint));

        // This node ID not in cluster
        assertThrows(IllegalArgumentException.class,
                () -> new StashConfig(new NodeConfig("z", 9000, Path.of("d")), new HttpConfig(300, 8), validCluster));

        // External port collides with own internalPort
        assertThrows(IllegalArgumentException.class,
                () -> new StashConfig(new NodeConfig("a", 9001, Path.of("d")), new HttpConfig(300, 8), validCluster));
    }
}
