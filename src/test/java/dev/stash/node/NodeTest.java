package dev.stash.node;

import dev.stash.config.HttpConfig;
import dev.stash.config.NodeConfig;
import dev.stash.config.StashConfig;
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
        node = new Node(new StashConfig(
                new NodeConfig("test", 0, tmp.resolve("data")),
                // stop timeout must exceed Jetty's 1 s shutdownIdleTimeout, which closes idle keep-alive connections
                new HttpConfig(300, 3)));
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
        assertTrue(response.body().contains("GetObject is not implemented yet."), response.body());
    }

    @Test
    void brokenPercentCodeReturnsInvalidUri() throws Exception {
        HttpResponse<String> response = get("/photos/a%FF");   // valid URL escape, but not UTF-8
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("<Code>InvalidURI</Code>"), response.body());
    }

    @Test
    void oddS3KeysReachHandlerUnchanged() throws Exception {
        // Jetty's default URI rules would reject or rewrite these; S3 allows them as key names.
        for (String path : new String[]{"/photos/a//b", "/photos/a/../b", "/photos/a%2Fb"}) {
            HttpResponse<String> response = get(path);
            assertEquals(501, response.statusCode(), path);
            assertTrue(response.body().contains("<Resource>" + path + "</Resource>"), path + " -> " + response.body());
        }
    }

    @Test
    void doesNotAdvertiseJettyVersion() throws Exception {
        HttpResponse<String> response = get("/health");
        assertTrue(response.headers().firstValue("Server").isEmpty(), response.headers().toString());
    }

    @Test
    void startCreatesDataDir() {
        assertTrue(Files.isDirectory(tmp.resolve("data")));
    }
}
