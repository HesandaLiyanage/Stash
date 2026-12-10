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
        return send("GET", path, HttpRequest.BodyPublishers.noBody());
    }

    private HttpResponse<String> send(String method, String path, HttpRequest.BodyPublisher body,
                                      String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + node.port() + path))
                .method(method, body);
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> put(String path, String body, String... headers) throws Exception {
        return send("PUT", path, HttpRequest.BodyPublishers.ofString(body), headers);
    }

    @Test
    void healthReturns200() throws Exception {
        HttpResponse<String> response = get("/health");
        assertEquals(200, response.statusCode());
        assertEquals("OK", response.body());
    }

    @Test
    void notYetImplementedActionsReturn501() throws Exception {
        HttpResponse<String> response = get("/photos");   // ListObjects v1: no list-type=2
        assertEquals(501, response.statusCode());
        assertTrue(response.body().contains("<Code>NotImplemented</Code>"), response.body());
    }

    @Test
    void objectRoundTrip() throws Exception {
        assertEquals(200, put("/photos", "").statusCode());

        HttpResponse<String> put = put("/photos/2024/cat%20pic.jpg", "hello", "Content-Type", "image/jpeg");
        assertEquals(200, put.statusCode());
        assertEquals("\"5d41402abc4b2a76b9719d911017c592\"", put.headers().firstValue("ETag").orElseThrow());

        HttpResponse<String> got = get("/photos/2024/cat%20pic.jpg");
        assertEquals(200, got.statusCode());
        assertEquals("hello", got.body());
        assertEquals("image/jpeg", got.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("\"5d41402abc4b2a76b9719d911017c592\"", got.headers().firstValue("ETag").orElseThrow());
        assertTrue(got.headers().firstValue("Last-Modified").isPresent());

        HttpResponse<String> head = send("HEAD", "/photos/2024/cat%20pic.jpg", HttpRequest.BodyPublishers.noBody());
        assertEquals(200, head.statusCode());
        assertEquals("5", head.headers().firstValue("Content-Length").orElseThrow());
        assertEquals("", head.body());

        assertEquals(204, send("DELETE", "/photos/2024/cat%20pic.jpg", HttpRequest.BodyPublishers.noBody()).statusCode());
        HttpResponse<String> gone = get("/photos/2024/cat%20pic.jpg");
        assertEquals(404, gone.statusCode());
        assertTrue(gone.body().contains("<Code>NoSuchKey</Code>"), gone.body());
        assertEquals(404, send("HEAD", "/photos/2024/cat%20pic.jpg", HttpRequest.BodyPublishers.noBody()).statusCode());

        assertEquals(204, send("DELETE", "/photos", HttpRequest.BodyPublishers.noBody()).statusCode());
    }

    @Test
    void awsChunkedUploadIsStoredUnwrapped() throws Exception {
        put("/photos", "");
        HttpResponse<String> put = put("/photos/cat.txt",
                "b\r\nhello world\r\n0\r\nx-amz-checksum-crc32:DUoRhQ==\r\n\r\n",
                "Content-Encoding", "aws-chunked",
                "x-amz-content-sha256", "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
                "x-amz-decoded-content-length", "11");
        assertEquals(200, put.statusCode(), put.body());
        assertEquals("hello world", get("/photos/cat.txt").body());
    }

    @Test
    void storageErrorsAreS3Errors() throws Exception {
        HttpResponse<String> noBucket = put("/nope/cat.jpg", "x");
        assertEquals(404, noBucket.statusCode());
        assertTrue(noBucket.body().contains("<Code>NoSuchBucket</Code>"), noBucket.body());

        HttpResponse<String> badName = put("/Bad_Name", "");
        assertEquals(400, badName.statusCode());
        assertTrue(badName.body().contains("<Code>InvalidBucketName</Code>"), badName.body());

        put("/photos", "");
        assertEquals(409, put("/photos", "").statusCode());
        put("/photos/cat.jpg", "x");
        HttpResponse<String> notEmpty = send("DELETE", "/photos", HttpRequest.BodyPublishers.noBody());
        assertEquals(409, notEmpty.statusCode());
        assertTrue(notEmpty.body().contains("<Code>BucketNotEmpty</Code>"), notEmpty.body());
    }

    @Test
    void brokenPercentCodeReturnsInvalidUri() throws Exception {
        HttpResponse<String> response = get("/photos/a%FF");   // valid URL escape, but not UTF-8
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("<Code>InvalidURI</Code>"), response.body());
    }

    @Test
    void oddS3KeysAreStoredAsDistinctObjects() throws Exception {
        // Jetty's default URI rules would reject or rewrite these; S3 allows them as key names.
        put("/photos", "");
        String[] paths = {"/photos/a//b", "/photos/a/../b", "/photos/a%2Fb"};
        for (String path : paths) {
            assertEquals(200, put(path, path).statusCode(), path);
        }
        for (String path : paths) {
            assertEquals(path, get(path).body(), path);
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

    @Test
    void listBuckets() throws Exception {
        put("/photos", "");
        put("/archive", "");
        HttpResponse<String> response = get("/");
        assertEquals(200, response.statusCode());
        String body = response.body();
        assertTrue(body.indexOf("<Name>archive</Name>") < body.indexOf("<Name>photos</Name>"), body);
        assertTrue(body.contains("<CreationDate>"), body);
    }

    @Test
    void listObjectsWithFoldersAndUrlEncoding() throws Exception {
        put("/photos", "");
        put("/photos/cats/tom.jpg", "t");
        put("/photos/cats/kit.jpg", "k");
        put("/photos/a%2Bb%20c.txt", "hello");   // key "a+b c.txt"

        HttpResponse<String> response = get("/photos?list-type=2&delimiter=%2F&encoding-type=url");
        assertEquals(200, response.statusCode());
        String body = response.body();
        assertTrue(body.contains("<Key>a%2Bb%20c.txt</Key>"), body);
        assertTrue(body.contains("<Size>5</Size>"), body);
        assertTrue(body.contains("<ETag>&quot;5d41402abc4b2a76b9719d911017c592&quot;</ETag>"), body);
        assertTrue(body.contains("<CommonPrefixes><Prefix>cats/</Prefix></CommonPrefixes>"), body);
        assertTrue(body.contains("<KeyCount>2</KeyCount>"), body);
        assertFalse(body.contains("tom.jpg"), body);

        HttpResponse<String> cats = get("/photos?list-type=2&prefix=cats%2F");
        assertTrue(cats.body().contains("<Key>cats/kit.jpg</Key>"), cats.body());
        assertTrue(cats.body().contains("<Key>cats/tom.jpg</Key>"), cats.body());
        assertFalse(cats.body().contains("a+b c.txt"), cats.body());
    }

    @Test
    void listObjectsPagesWithContinuationToken() throws Exception {
        put("/photos", "");
        for (String key : new String[] {"1", "2", "3"}) {
            put("/photos/" + key, key);
        }
        HttpResponse<String> first = get("/photos?list-type=2&max-keys=2");
        assertTrue(first.body().contains("<IsTruncated>true</IsTruncated>"), first.body());
        assertTrue(first.body().contains("<Key>2</Key>") && !first.body().contains("<Key>3</Key>"), first.body());
        String token = first.body().replaceAll(".*<NextContinuationToken>(.*)</NextContinuationToken>.*", "$1");

        HttpResponse<String> second = get("/photos?list-type=2&max-keys=2&continuation-token=" + token);
        assertTrue(second.body().contains("<IsTruncated>false</IsTruncated>"), second.body());
        assertTrue(second.body().contains("<Key>3</Key>") && !second.body().contains("<Key>2</Key>"), second.body());
    }

    @Test
    void listObjectsErrors() throws Exception {
        assertEquals(404, get("/nope?list-type=2").statusCode());
        put("/photos", "");
        HttpResponse<String> badMax = get("/photos?list-type=2&max-keys=lots");
        assertEquals(400, badMax.statusCode());
        assertTrue(badMax.body().contains("<Code>InvalidArgument</Code>"), badMax.body());
        assertEquals(400, get("/photos?list-type=2&continuation-token=%25%25").statusCode());
    }
}
