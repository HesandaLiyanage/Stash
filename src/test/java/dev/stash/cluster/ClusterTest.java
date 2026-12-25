package dev.stash.cluster;

import dev.stash.api.error.S3Exception;
import dev.stash.config.*;
import dev.stash.node.Node;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ClusterTest {
    @TempDir Path root;
    Node[] nodes = new Node[6];
    List<String> urls = new ArrayList<>();
    String token = UUID.randomUUID().toString();

    @BeforeEach void start() throws Exception {
        for (int i=0; i<6; i++) {
            try (var socket = new java.net.ServerSocket(0)) {
                urls.add("http://localhost:" + socket.getLocalPort());
            }
        }
        for (int i=0; i<6; i++) start(i);
    }

    void start(int i) throws Exception {
        // External S3 port (0 = ephemeral, separate from horizontal internalPort in urls)
        var cfg = new NodeConfig("abcdef".substring(i,i+1), 0, root.resolve("n"+i));
        nodes[i] = new Node(new StashConfig(cfg, new HttpConfig(5,0)), urls, token);
        nodes[i].start();
    }

    @AfterEach void stop() throws Exception {
        for (Node node : nodes) if (node != null) node.stop();
    }

    @Test void rejectPrepareRoutedToAnotherLiveMember() throws Exception {
        nodes[0].cluster().createBucket("photos");
        var call = new ShardStore.Call("prepare","photos","cat",UUID.randomUUID().toString(),0,0);
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(urls.getFirst()+"/internal/shard"))
                .header("X-Stash-Secret",token).header("X-Stash-Call",call.encode())
                .header("X-Stash-Target","c")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("wrong piece")).build();
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            assertEquals(421,client.send(request,java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        try (var files = Files.walk(root)) {
            assertFalse(files.anyMatch(f -> f.getFileName().toString().startsWith("prepare-")));
        }
    }

    @Test void quorumAndRepair() throws Exception {
        var writer = nodes[0].cluster();
        var reader = nodes[1].cluster();
        byte[] bytes = new byte[1048581];
        new Random(42).nextBytes(bytes);
        writer.createBucket("photos");
        writer.put("photos","cat","text/plain",new ByteArrayInputStream(bytes));
        try (var paths = Files.walk(root)) {
            var shard = paths.filter(p -> p.getFileName().toString().startsWith("data-")).findFirst().orElseThrow();
            byte[] original = Files.readAllBytes(shard);
            Files.write(shard,new byte[]{19},StandardOpenOption.WRITE);
            try (var body = reader.get("photos","cat").body()) {
                assertArrayEquals(bytes,body.readAllBytes());
            }
            await(() -> Arrays.equals(original, Files.readAllBytes(shard)));
        }
        nodes[5].stop();
        await(() -> writer.live()==5);
        writer.put("photos","dog","x",new ByteArrayInputStream(bytes));
        writer.delete("photos","cat");
        nodes[4].stop();
        await(() -> writer.live()==4);
        var failure = assertThrows(S3Exception.class, () -> writer.put("photos","bad","x",new InputStream(){
            public int read() { throw new AssertionError("body read before quorum"); }
        }));
        assertEquals(503,failure.status());
        try (var body = reader.get("photos","dog").body()) {
            assertArrayEquals(bytes,body.readAllBytes());
        }
        nodes[3].stop();
        await(() -> writer.live()==3);
        assertEquals(503,assertThrows(S3Exception.class,()->writer.head("photos","dog")).status());
        for (int i=3;i<6;i++) start(i);
        await(() -> writer.live()==6);
        await(() -> {
            try (var files = Files.walk(root.resolve("n5"))) {
                return files.filter(p -> p.endsWith("meta")).anyMatch(p -> {
                    try { return Files.readString(p).contains("key=dog"); }
                    catch (IOException e) { throw new UncheckedIOException(e); }
                });
            }
        });
        assertEquals(List.of("dog"),reader.listObjects("photos","").stream().map(m->m.key()).toList());
    }

    @Test void everyPairCanDisappearAcrossCoordinators() throws Exception {
        var writer = nodes[0].cluster();
        writer.createBucket("photos");
        byte[] data = new byte[1048593];
        new Random(709).nextBytes(data);
        writer.put("photos","large","application/octet-stream",new ByteArrayInputStream(data));
        for (int a=0;a<6;a++) for (int b=a+1;b<6;b++) {
            nodes[a].stop();
            nodes[b].stop();
            int alive = 0;
            while (alive==a || alive==b) alive++;
            var reader = nodes[alive].cluster();
            try (var body = reader.get("photos","large").body()) {
                assertArrayEquals(data,body.readAllBytes(),"missing "+a+" and "+b);
            }
            start(a);
            start(b);
            await(() -> reader.live()==6);
        }
    }

    @Test void idlePeerAndUnauthorizedInternalCall() throws Exception {
        var reader = nodes[0].cluster();
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            // Unauthorized call on the horizontal internal port must be rejected with 403.
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(urls.getFirst()+"/internal/shard")).build();
            var response = http.send(request,java.net.http.HttpResponse.BodyHandlers.discarding());
            assertEquals(403,response.statusCode());

            // External S3 port must never handle internal shard RPCs (even with valid internal headers).
            var call = new ShardStore.Call("meta","photos","cat","",0,0);
            var externalReq = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://localhost:"+nodes[0].port()+"/internal/shard"))
                    .header("X-Stash-Secret",token).header("X-Stash-Target","a").header("X-Stash-Call",call.encode())
                    .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build();
            var externalResp = http.send(externalReq,java.net.http.HttpResponse.BodyHandlers.discarding());
            assertNotEquals(200, externalResp.statusCode());
        }
        nodes[4].stop();
        try (var stalled = new java.net.ServerSocket(java.net.URI.create(urls.get(4)).getPort())) {
            var before = System.nanoTime();
            await(() -> reader.live()==5);
            assertTrue(System.nanoTime()-before<5_000_000_000L);
        }
        start(4);
        await(() -> reader.live()==6);
    }

    @Test void midUploadFailureAndCompetingWriters() throws Exception {
        var writer = nodes[0].cluster();
        writer.createBucket("photos");
        byte[] data = new byte[2097171];
        new Random(1).nextBytes(data);
        var source = new FilterInputStream(new ByteArrayInputStream(data)) {
            boolean stopped;
            @Override public int read(byte[] bytes,int off,int len) throws IOException {
                if (!stopped && available()<data.length) {
                    stopped=true;
                    try { nodes[5].stop(); }
                    catch (Exception e) { throw new IOException(e); }
                }
                return super.read(bytes,off,len);
            }
        };
        writer.put("photos","during","x",source);
        try (var in = nodes[1].cluster().get("photos","during").body()) {
            assertArrayEquals(data,in.readAllBytes());
        }
        start(5);
        await(() -> writer.live()==6);
        byte[] other = new byte[12345];
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> writer.put("photos","race","x",new ByteArrayInputStream(data)));
            var second = pool.submit(() -> nodes[1].cluster().put("photos","race","x",new ByteArrayInputStream(other)));
            int successes=0;
            for (var f : List.of(first,second)) {
                try { f.get(); successes++; }
                catch (java.util.concurrent.ExecutionException e) {
                    assertEquals(503,assertInstanceOf(S3Exception.class,e.getCause()).status());
                }
            }
            assertTrue(successes>=1);
        }
        try (var in = writer.get("photos","race").body()) {
            byte[] seen = in.readAllBytes();
            assertTrue(Arrays.equals(data,seen)||Arrays.equals(other,seen));
        }
    }

    @Test void repeatedInterruptedUploadsReleaseResources() throws Exception {
        var writer = nodes[0].cluster();
        writer.createBucket("photos");
        byte[] block = new byte[1 << 20];
        for (int i=0; i<36; i++) {
            var interrupted = new FilterInputStream(new ByteArrayInputStream(block)) {
                @Override public int read(byte[] b,int offset,int length) throws IOException {
                    if (available()==0) throw new EOFException("client disconnected");
                    return super.read(b,offset,length);
                }
            };
            assertThrows(EOFException.class, () -> writer.put("photos","cut","x",interrupted));
        }
        // Platform thread counts include Jetty workers and omit virtual timers.
        await(() -> ProgressStream.activeTimers()==0);
        try (var files = Files.walk(root)) {
            assertFalse(files.anyMatch(Files::isRegularFile), "staged files survived an upload failure");
        }
        Path descriptors = Path.of("/proc/self/fd");
        if (Files.isDirectory(descriptors)) {
            try (var files = Files.list(descriptors)) {
                for (var fd : files.toList()) {
                    try {
                        assertFalse(Files.readSymbolicLink(fd).startsWith(root), "open staging file");
                    } catch (NoSuchFileException closed) {
                        // Descriptor closed between listing and readlink.
                    }
                }
            }
        }
        writer.put("photos","cut","x",new ByteArrayInputStream(block));
    }

    @Test void smallObjectBoundariesAndDegradedReads() throws Exception {
        var writer = nodes[0].cluster();
        var reader = nodes[1].cluster();
        writer.createBucket("small");
        for (int size : new int[] {0, 1, 4096, 16384, 16385}) {
            byte[] data = new byte[size];
            new Random(size + 7L).nextBytes(data);
            String key = "obj-" + size;
            writer.put("small", key, "application/octet-stream", new ByteArrayInputStream(data));
            try (var body = reader.get("small", key).body()) {
                assertArrayEquals(data, body.readAllBytes(), "healthy size " + size);
            }
        }
        nodes[4].stop();
        nodes[5].stop();
        await(() -> reader.live() == 4);
        for (int size : new int[] {0, 1, 4096, 16384, 16385}) {
            byte[] expected = new byte[size];
            new Random(size + 7L).nextBytes(expected);
            try (var body = reader.get("small", "obj-" + size).body()) {
                assertArrayEquals(expected, body.readAllBytes(), "degraded size " + size);
            }
        }
        start(4);
        start(5);
        await(() -> reader.live() == 6);
    }

    static void await(java.util.concurrent.Callable<Boolean> check) throws Exception {
        for(int i=0;i<150;i++) {
            if(check.call()) return;
            Thread.sleep(100);
        }
        fail("cluster did not converge");
    }
}
