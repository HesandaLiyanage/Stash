package dev.stash.cluster;

import java.io.*;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProgressStreamTest {
    @Test void progressExtendsTheDeadlineAndClosingCancelsIt() throws Exception {
        var expired = new CountDownLatch(1);
        try (var input = new ProgressStream(new ByteArrayInputStream(new byte[100]),
                Duration.ofMillis(500),expired::countDown)) {
            for (int i=0; i<8; i++) {
                Thread.sleep(100);
                assertEquals(1,input.read(new byte[1]));
            }
        }
        assertFalse(expired.await(600,TimeUnit.MILLISECONDS));
    }

    @Test void stalledPeerCancelsAndCloses() throws Exception {
        var expired = new CountDownLatch(1);
        var pipe = new PipedInputStream();
        try (var output = new PipedOutputStream(pipe);
             var input = new ProgressStream(pipe,Duration.ofMillis(200),expired::countDown)) {
            assertTrue(expired.await(2,TimeUnit.SECONDS));
            assertThrows(IOException.class,() -> output.write(1));
        }
    }
}
