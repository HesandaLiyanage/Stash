package dev.stash.node;

import dev.stash.config.HttpConfig;
import dev.stash.config.NodeConfig;
import dev.stash.config.StashConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.stream.Stream;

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

    // ---- upload integrity: every refused upload keeps the old version and leaves no stray file ----

    /** Uploads "hello" to /photos/cat.txt, so each test can check that a refused upload did not touch it. */
    private void putFirstVersion() throws Exception {
        put("/photos", "");
        assertEquals(200, put("/photos/cat.txt", "hello").statusCode());
    }

    private void assertFirstVersionIntact() throws Exception {
        assertEquals("hello", get("/photos/cat.txt").body());
        assertEquals(6, shardFiles(), "only the first version's 6 shard files may exist");
    }

    /** Shard files of bucket "photos" over all 6 disk folders: 6 per stored version. */
    private long shardFiles() throws Exception {
        long count = 0;
        for (int disk = 0; disk < 6; disk++) {
            Path bucket = tmp.resolve("data/disk-" + disk + "/photos");
            if (Files.isDirectory(bucket)) {
                // Files.walk stats each file after enumeration. A concurrent abort can
                // unlink the shard in that interval, so count directory entries directly.
                try (Stream<Path> directories = Files.list(bucket)) {
                    for (Path dir : directories.toList()) {
                        try (var files = Files.newDirectoryStream(dir,"data-*")) {
                            for (Path ignored : files) count++;
                        } catch (java.nio.file.NoSuchFileException removedDuringAbort) {
                            // A vanished directory no longer contains staged writes.
                        }
                    }
                }
            }
        }
        return count;
    }

    private static void assertS3Error(HttpResponse<String> response, int status, String code) {
        assertEquals(status, response.statusCode(), response.body());
        assertTrue(response.body().contains("<Code>" + code + "</Code>"), response.body());
    }

    @Test
    void wrongContentMd5IsRefused() throws Exception {
        putFirstVersion();
        // base64 MD5 of "hello", sent with a different body
        assertS3Error(put("/photos/cat.txt", "hellO", "Content-MD5", "XUFAKrxLKna5cZ2REBfFkg=="), 400, "BadDigest");
        assertS3Error(put("/photos/cat.txt", "hellO", "Content-MD5", "nope"), 400, "InvalidDigest");
        assertFirstVersionIntact();
        assertEquals(200, put("/photos/cat.txt", "hello", "Content-MD5", "XUFAKrxLKna5cZ2REBfFkg==").statusCode());
    }

    @Test
    void wrongChecksumIsRefused() throws Exception {
        putFirstVersion();
        assertS3Error(put("/photos/cat.txt", "hellO", "x-amz-checksum-crc64nvme", "akP7S61aVgc="), 400, "BadDigest");
        assertS3Error(put("/photos/cat.txt", "hellO",
                "x-amz-content-sha256", "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
                400, "XAmzContentSHA256Mismatch");
        assertFirstVersionIntact();
    }

    @Test
    void wrongTrailerChecksumIsRefused() throws Exception {
        putFirstVersion();
        HttpResponse<String> response = put("/photos/cat.txt",
                "b\r\nhellO world\r\n0\r\nx-amz-checksum-crc32:DUoRhQ==\r\n\r\n",
                "Content-Encoding", "aws-chunked",
                "x-amz-content-sha256", "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
                "x-amz-decoded-content-length", "11",
                "x-amz-trailer", "x-amz-checksum-crc32");
        assertS3Error(response, 400, "BadDigest");
        assertFirstVersionIntact();
    }

    @Test
    void uploadWithoutLengthIsRefused() throws Exception {
        putFirstVersion();
        // A publisher with no known length makes HttpClient send Transfer-Encoding: chunked.
        Flow.Publisher<java.nio.ByteBuffer> unknownLength = HttpRequest.BodyPublishers.ofString("hellO")::subscribe;
        HttpResponse<String> response = send("PUT", "/photos/cat.txt", HttpRequest.BodyPublishers.fromPublisher(unknownLength));
        assertS3Error(response, 411, "MissingContentLength");
        assertFirstVersionIntact();
    }

    @Test
    void keyLimitIs1024Bytes() throws Exception {
        put("/photos", "");
        assertEquals(200, put("/photos/" + "a".repeat(1024), "x").statusCode());
        assertS3Error(put("/photos/" + "a".repeat(1025), "x"), 400, "KeyTooLongError");
        // UTF-8 bytes count, not characters: "é" is 2 bytes.
        assertS3Error(put("/photos/" + "%C3%A9".repeat(513), "x"), 400, "KeyTooLongError");
        assertEquals(400, get("/photos/" + "a".repeat(1025)).statusCode());
    }

    @Test
    void tooLargeIsRefusedBeforeTheBodyIsSent() throws Exception {
        putFirstVersion();
        // The client waits for "100 Continue" before sending 6 GiB; we answer with the error instead.
        String response = raw("PUT /photos/cat.txt HTTP/1.1\r\nHost: x\r\nContent-Length: " + (6L << 30)
                + "\r\nExpect: 100-continue\r\n\r\n", "");
        assertTrue(response.startsWith("HTTP/1.1 400"), response);
        assertTrue(response.contains("<Code>EntityTooLarge</Code>"), response);
        assertFalse(response.contains("100 Continue"), response);
        assertFirstVersionIntact();
    }

    @Test
    void clientThatHangsUpMidBodyLeavesNothingBehind() throws Exception {
        putFirstVersion();
        try (LogCapture log = new LogCapture()) {
            try (Socket socket = new Socket("localhost", node.port())) {
                OutputStream out = socket.getOutputStream();
                out.write(("PUT /photos/cat.txt HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nhellO")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                // Hang up only once the server is really writing the new version.
                waitUntil(() -> shardFiles() == 12, "the upload never started writing");
            }
            waitUntil(() -> shardFiles() == 6, "the new shard files were not cleaned up");
            assertTrue(log.waitFor("client went away"), log.text());
            assertServerFaultFree(log.text());
        }
        assertFirstVersionIntact();
    }

    @Test
    void clientThatStopsSendingButStillListensGetsNoReply() throws Exception {
        putFirstVersion();
        try (Socket socket = new Socket("localhost", node.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("PUT /photos/cat.txt HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nhellO")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.shutdownOutput();   // half-close: no more body, but still reading
            String reply = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertEquals("", reply, "the connection must be closed without an error page");
        }
        waitUntil(() -> shardFiles() == 6, "the new shard files were not cleaned up");
        assertFirstVersionIntact();
    }

    @Test
    void clientThatHangsUpMidDownloadIsNotAServerError() throws Exception {
        put("/photos", "");
        assertEquals(200, send("PUT", "/photos/big.bin",
                HttpRequest.BodyPublishers.ofByteArray(new byte[32 << 20])).statusCode());
        try (LogCapture log = new LogCapture()) {
            try (Socket socket = new Socket("localhost", node.port())) {
                socket.getOutputStream().write("GET /photos/big.bin HTTP/1.1\r\nHost: x\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                readHeaders(socket.getInputStream());
            }   // hang up with ~32 MB still to send
            assertTrue(log.waitFor("client went away"), log.text());
            assertServerFaultFree(log.text());
        }
        assertEquals("OK", get("/health").body());
    }

    @Test
    void failedRequestsLeakNoFileHandles() throws Exception {
        putFirstVersion();
        put("/big", "");   // own bucket, so the shard file count of "photos" stays 6
        assertEquals(200, send("PUT", "/big/big.bin",
                HttpRequest.BodyPublishers.ofByteArray(new byte[4 << 20])).statusCode());
        Runnable[] failures = {
                () -> hangUpMidUpload(),
                () -> hangUpMidDownload(),
                () -> rawQuietly("PUT /photos/cat.txt HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n"
                        + "Content-MD5: AAAAAAAAAAAAAAAAAAAAAA==\r\nConnection: close\r\n\r\nhellO"),
        };
        for (Runnable failure : failures) {
            failure.run();   // warm up: classes loaded, pools filled
        }
        Thread.sleep(500);
        long before = openFiles();

        for (int i = 0; i < 30; i++) {
            for (Runnable failure : failures) {
                failure.run();
            }
        }

        waitUntil(() -> openFiles() <= before + 5, "open files grew: " + before + " before");
        waitUntil(() -> shardFiles() == 6, "aborted uploads left shard files behind");
        assertFirstVersionIntact();
    }

    @Test
    void twoDamagedShardsAreRebuiltAndTheDownloadIsCorrect() throws Exception {
        putFirstVersion();
        truncate(shardFile(0), 2);
        Files.delete(shardFile(3));
        try (LogCapture log = new LogCapture()) {
            assertEquals("hello", get("/photos/cat.txt").body());
            assertTrue(log.waitFor("bad block 0 in shard 0"), log.text());
        }
    }

    @Test
    void threeDamagedShardsAreAServerErrorBeforeAnyBodyIsSent() throws Exception {
        putFirstVersion();
        for (int disk : new int[] {0, 1, 4}) {
            truncate(shardFile(disk), 2);
        }
        try (LogCapture log = new LogCapture()) {
            HttpResponse<String> response = get("/photos/cat.txt");
            assertS3Error(response, 500, "InternalError");
            assertTrue(log.waitFor("NotEnoughShardsException"), log.text());
        }
    }

    @Test
    void shardFilesThatShrinkMidDownloadCutTheConnection() throws Exception {
        put("/photos", "");
        int size = 32 << 20;
        assertEquals(200, send("PUT", "/photos/big.bin",
                HttpRequest.BodyPublishers.ofByteArray(new byte[size])).statusCode());
        try (Socket socket = new Socket("localhost", node.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("GET /photos/big.bin HTTP/1.1\r\nHost: x\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            InputStream in = socket.getInputStream();
            String headers = readHeaders(in);
            assertTrue(headers.startsWith("HTTP/1.1 200"), headers);
            for (int disk : new int[] {0, 1, 2}) {
                truncate(shardFile(disk), 1000);   // the server has the files open and is sending them
            }

            long received = in.transferTo(OutputStream.nullOutputStream());   // ends when the server cuts us off
            assertTrue(received < size, "a short body must never arrive as a complete response");
        }
    }

    // ---- helpers for the failure tests ----

    interface Condition {
        boolean holds() throws Exception;
    }

    private static void waitUntil(Condition condition, String message) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.holds()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(20);
        }
    }

    /** Nothing may be logged as our fault when the client caused the failure. */
    private static void assertServerFaultFree(String log) {
        assertFalse(log.contains(" ERROR ") || log.contains(" WARN ") || log.contains("Exception"), log);
    }

    /** The one shard file on a disk (tests that use it store a single object). */
    private Path shardFile(int disk) throws Exception {
        Path root = tmp.resolve("data/disk-" + disk);
        try (Stream<Path> files = Files.walk(root)) {
            List<Path> data = files.filter(f -> f.getFileName().toString().startsWith("data-")).toList();
            assertEquals(1, data.size(), data.toString());
            return data.getFirst();
        }
    }

    private static void truncate(Path file, long size) throws Exception {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(size);
        }
    }

    private static long openFiles() {
        return ((com.sun.management.UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
                .getOpenFileDescriptorCount();
    }

    /** Reads up to and including the blank line after the response headers. */
    private static String readHeaders(InputStream in) throws Exception {
        StringBuilder headers = new StringBuilder();
        while (!headers.toString().endsWith("\r\n\r\n")) {
            int c = in.read();
            if (c < 0) {
                break;
            }
            headers.append((char) c);
        }
        return headers.toString();
    }

    private void hangUpMidUpload() {
        try (Socket socket = new Socket("localhost", node.port())) {
            socket.getOutputStream().write(("PUT /photos/cat.txt HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nhel")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            Thread.sleep(20);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void hangUpMidDownload() {
        try (Socket socket = new Socket("localhost", node.port())) {
            socket.getOutputStream().write("GET /big/big.bin HTTP/1.1\r\nHost: x\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            readHeaders(socket.getInputStream());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void rawQuietly(String request) {
        try {
            raw(request, "");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Sends raw HTTP and returns everything the server answers until it closes or goes quiet. */
    private String raw(String head, String body) throws Exception {
        try (Socket socket = new Socket("localhost", node.port())) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            out.write((head + body).getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            StringBuilder response = new StringBuilder();
            byte[] buffer = new byte[4096];
            try {
                int n;
                while ((n = in.read(buffer)) > 0) {
                    response.append(new String(buffer, 0, n, StandardCharsets.US_ASCII));
                    if (response.indexOf("</Error>") >= 0) {
                        break;
                    }
                }
            } catch (java.net.SocketTimeoutException ignored) {
                // server kept the connection open; what we have is the answer
            }
            return response.toString();
        }
    }
}
