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
        var cfg = new NodeConfig("abcdef".substring(i,i+1), java.net.URI.create(urls.get(i)).getPort(), root.resolve("n"+i));
        nodes[i] = new Node(new StashConfig(cfg, new HttpConfig(5,0)), urls, token);
        nodes[i].start();
    }

    @AfterEach void stop() throws Exception {
        for (Node node : nodes) if (node != null) node.stop();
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

    static void await(java.util.concurrent.Callable<Boolean> check) throws Exception {
        for(int i=0;i<150;i++) {
            if(check.call()) return;
            Thread.sleep(100);
        }
        fail("cluster did not converge");
    }
}
