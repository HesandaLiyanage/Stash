package dev.stash.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class NodeConfigTest {

    @TempDir
    Path tmp;

    @Test
    void loadsConfigFromYaml() throws Exception {
        Path yaml = tmp.resolve("node.yaml");
        Files.writeString(yaml, """
                node:
                  id: a
                  port: 9000
                  dataDir: ./data/a
                """);
        NodeConfig config = NodeConfig.load(yaml);
        assertEquals(new NodeConfig("a", 9000, Path.of("./data/a")), config);
    }

    @Test
    void rejectsUnknownYamlKey() throws Exception {
        Path yaml = tmp.resolve("node.yaml");
        Files.writeString(yaml, """
                node:
                  id: a
                  prot: 9000
                  dataDir: ./data/a
                """);
        assertThrows(Exception.class, () -> NodeConfig.load(yaml));
    }

    @Test
    void rejectsMissingPort() throws Exception {
        Path yaml = tmp.resolve("node.yaml");
        Files.writeString(yaml, """
                node:
                  id: a
                  dataDir: ./data/a
                """);
        Exception e = assertThrows(Exception.class, () -> NodeConfig.load(yaml));
        assertTrue(e.getMessage().contains("port"), e.getMessage());
    }

    @Test
    void rejectsBadPort() {
        assertThrows(IllegalArgumentException.class, () -> new NodeConfig("a", 70000, Path.of("d")));
    }
}
