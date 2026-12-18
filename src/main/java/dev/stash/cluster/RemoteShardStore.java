package dev.stash.cluster;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.LoggerFactory;

final class RemoteShardStore implements ShardStore {
    final HttpClient client;
    final String url, token;
    final LongAdder transitions;
    private volatile boolean live = true;

    RemoteShardStore(HttpClient client, String url, String token, LongAdder transitions) {
        this.client = client;
        this.url = url;
        this.token = token;
        this.transitions = transitions;
    }

    @Override public boolean up() { return live; }

    private synchronized void mark(boolean state) {
        if (state == live) return;
        live = state;
        transitions.increment();
        LoggerFactory.getLogger(getClass()).info("{} {}",url,state ? "up" : "down");
    }

    void probe() {
        try {
            var req = HttpRequest.newBuilder(URI.create(url+"/health")).timeout(Duration.ofMillis(800)).build();
            mark(client.send(req,HttpResponse.BodyHandlers.discarding()).statusCode()==200);
        } catch (IOException e) {
            mark(false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override public InputStream call(Call q,InputStream body) throws IOException {
        if (!live) throw new IOException("peer down");
        boolean upload = q.op().equals("prepare") || q.op().equals("commit");
        var req = HttpRequest.newBuilder(URI.create(url+"/internal/shard"))
                .header("X-Stash-Secret",token).header("X-Stash-Call",q.encode())
                .timeout(Duration.ofSeconds(upload ? 20 : 4))
                .POST(upload ? HttpRequest.BodyPublishers.ofInputStream(() -> body) : HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<InputStream> response;
        try {
            response = client.send(req,HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (IOException e) {
            mark(false);
            throw e;
        }
        if (response.statusCode()!=200) {
            response.body().close();
            throw new IOException("peer error "+response.statusCode());
        }
        // HttpClient request timeouts end at headers for ofInputStream. Bound the body too.
        return new FilterInputStream(response.body()) {
            private final Thread watchdog = Thread.startVirtualThread(() -> {
                try {
                    Thread.sleep(15000);
                    in.close();
                } catch (InterruptedException closed) {
                    Thread.currentThread().interrupt();
                } catch (IOException timeout) {
                    RemoteShardStore.this.mark(false);
                }
            });
            @Override public void close() throws IOException {
                watchdog.interrupt();
                super.close();
            }
        };
    }
}
