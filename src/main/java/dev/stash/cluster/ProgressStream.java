package dev.stash.cluster;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Bound stalls without putting an absolute time limit on a healthy large transfer. */
final class ProgressStream extends FilterInputStream {
    private static final java.util.concurrent.atomic.AtomicInteger activeTimers =
            new java.util.concurrent.atomic.AtomicInteger();

    static int activeTimers() { return activeTimers.get(); }

    private volatile long lastProgress = System.nanoTime();
    private final Thread timer;
    private volatile boolean closed;

    ProgressStream(InputStream source, Duration idle, Runnable onTimeout) {
        super(source);
        timer = Thread.startVirtualThread(() -> {
            activeTimers.incrementAndGet();
            try {
                while (!closed) {
                    long left = idle.toNanos() - (System.nanoTime() - lastProgress);
                    if (left <= 0) {
                        try {
                            source.close();
                        } finally {
                            if (!closed) onTimeout.run();
                        }
                        return;
                    }
                    TimeUnit.NANOSECONDS.sleep(left);
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                org.slf4j.LoggerFactory.getLogger(getClass()).debug("Timeout closing stream",e);
            } finally {
                activeTimers.decrementAndGet();
            }
        });
    }

    @Override public int read() throws IOException {
        int value = in.read();
        if (value >= 0) lastProgress = System.nanoTime();
        return value;
    }

    @Override public int read(byte[] b,int off,int len) throws IOException {
        int n = in.read(b,off,len);
        if (n > 0) lastProgress = System.nanoTime();
        return n;
    }

    @Override public void close() throws IOException {
        closed = true;
        timer.interrupt();
        super.close();
    }
}
