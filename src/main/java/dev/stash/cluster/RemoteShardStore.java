package dev.stash.cluster;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.LoggerFactory;

final class RemoteShardStore implements ShardStore {
    final HttpClient client;
    final String url, target, token;
    final LongAdder transitions;
    private volatile boolean live = true;

    RemoteShardStore(HttpClient client, String url, String target, String token, LongAdder transitions) {
        this.client = client;
        this.url = url;
        this.target = target;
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
            var reply = client.send(req,HttpResponse.BodyHandlers.discarding());
            mark(reply.statusCode()==200 && target.equals(reply.headers().firstValue("X-Stash-Node").orElse("")));
        } catch (IOException e) {
            mark(false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override public InputStream call(Call q,InputStream body) throws IOException {
        if (!live) throw new IOException("peer down");
        boolean upload = q.op().equals("prepare") || q.op().equals("commit");
        boolean streamingRead = q.op().equals("read");
        byte[] bufferedBody = upload && body instanceof ByteArrayInputStream ? body.readAllBytes() : null;
        Thread sender = Thread.currentThread();
        if (!streamingRead) {
            HttpResponse<byte[]> response;
            try (var source = upload && bufferedBody == null ? new ProgressStream(body,Duration.ofSeconds(15),sender::interrupt) : null) {
                var req = HttpRequest.newBuilder(URI.create(url+"/internal/shard"))
                        .header("X-Stash-Target",target)
                        .header("X-Stash-Secret",token).header("X-Stash-Call",q.encode())
                        .timeout(upload && bufferedBody == null ? Duration.ofMinutes(5) : Duration.ofSeconds(4))
                        .POST(bufferedBody != null ? HttpRequest.BodyPublishers.ofByteArray(bufferedBody)
                                : upload ? HttpRequest.BodyPublishers.ofInputStream(() -> source)
                                : HttpRequest.BodyPublishers.noBody())
                        .build();
                response = client.send(req,HttpResponse.BodyHandlers.ofByteArray());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            } catch (IOException e) {
                mark(false);
                throw e;
            }
            if (response.statusCode()!=200) {
                if (response.statusCode()==421) mark(false);
                throw new IOException("peer error "+response.statusCode());
            }
            return new ByteArrayInputStream(response.body());
        }
        HttpResponse<InputStream> response;
        try {
            var req = HttpRequest.newBuilder(URI.create(url+"/internal/shard"))
                    .header("X-Stash-Target",target)
                    .header("X-Stash-Secret",token).header("X-Stash-Call",q.encode())
                    .timeout(Duration.ofSeconds(4))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            response = client.send(req,HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (IOException e) {
            mark(false);
            throw e;
        }
        if (response.statusCode()!=200) {
            if (response.statusCode()==421) mark(false);
            response.body().close();
            throw new IOException("peer error "+response.statusCode());
        }
        return new ProgressStream(response.body(),Duration.ofSeconds(5),() -> mark(false));
    }
}
