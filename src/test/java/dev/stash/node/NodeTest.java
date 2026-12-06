package dev.stash.node;

import dev.stash.config.NodeConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Starts a real Node on a free port and talks to it over HTTP. */
class NodeTest {

    @TempDir
    Path tmp;

    private Node node;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void startNode() throws Exception {
        node = new Node(new NodeConfig("test", 0, tmp.resolve("data")));
        node.start();
    }

    @AfterEach
    void stopNode() throws Exception {
        node.stop();
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + node.port() + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthReturns200() throws Exception {
        HttpResponse<String> response = get("/health");
        assertEquals(200, response.statusCode());
        assertEquals("OK", response.body());
    }

    @Test
    void otherPathsReturnS3NotImplemented() throws Exception {
        HttpResponse<String> response = get("/photos/cat.jpg");
        assertEquals(501, response.statusCode());
        assertTrue(response.body().contains("<Code>NotImplemented</Code>"));
        assertTrue(response.body().contains("<Resource>/photos/cat.jpg</Resource>"));
    }

    @Test
    void startCreatesDataDir() {
        assertTrue(Files.isDirectory(tmp.resolve("data")));
    }
}
