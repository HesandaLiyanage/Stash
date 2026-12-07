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
    }
}
