package dev.stash.cluster;

import dev.stash.cluster.ShardStore.Call;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.Executors;

/**
 * Dedicated horizontal HTTP server for peer-to-peer shard RPCs and peer health probes.
 * Sits directly above {@link LocalShardStore} on its own internal port (never exposed through HAProxy),
 * keeping node-to-node traffic completely separate from the external S3 {@code NodeHandler}.
 */
final class InternalShardServer {

    private final String nodeId;
    private final byte[] secretBytes;
    private final LocalShardStore local;
    private final Server server;
    private final ServerConnector connector;

    InternalShardServer(String nodeId, int port, String secret, LocalShardStore local) {
        this.nodeId = nodeId;
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.local = local;

        QueuedThreadPool threads = new QueuedThreadPool();
        threads.setName("internal-" + nodeId);
        threads.setVirtualThreadsExecutor(Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("internal-" + nodeId + "-", 1).factory()));
        this.server = new Server(threads);

        HttpConfiguration http = new HttpConfiguration();
        http.setRequestHeaderSize(32768);
        http.setSendServerVersion(false);

        this.connector = new ServerConnector(server, new HttpConnectionFactory(http));
        connector.setPort(port);
        connector.setIdleTimeout(300_000L);
        server.addConnector(connector);
        server.setHandler(new ShardHandler());
        server.setStopTimeout(5_000L);
    }

    void start() throws Exception {
        server.start();
    }

    void stop() throws Exception {
        server.stop();
    }

    int port() {
        return connector.getLocalPort();
    }

    private final class ShardHandler extends Handler.Abstract {

        @Override
        public boolean handle(Request request, Response response, Callback callback) {
            String path = request.getHttpURI().getPath();
            if ("/health".equals(path) && HttpMethod.GET.is(request.getMethod())) {
                handleHealth(response, callback);
                return true;
            }
            if ("/internal/shard".equals(path)) {
                handleShardCall(request, response, callback);
                return true;
            }
            response.setStatus(404);
            callback.succeeded();
            return true;
        }

        private void handleHealth(Response response, Callback callback) {
            response.getHeaders().put("X-Stash-Node", nodeId);
            response.setStatus(local.healthy() ? 200 : 503);
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain; charset=utf-8");
            Content.Sink.write(response, true, "OK", callback);
        }

        private void handleShardCall(Request request, Response response, Callback callback) {
            String supplied = request.getHeaders().get("X-Stash-Secret");
            if (supplied == null || !MessageDigest.isEqual(secretBytes, supplied.getBytes(StandardCharsets.UTF_8))) {
                response.setStatus(403);
                callback.succeeded();
                return;
            }
            // A cached address may belong to another live member after a restart.
            // Reject before opening the shared per-upload temporary filename.
            if (!nodeId.equals(request.getHeaders().get("X-Stash-Target"))) {
                response.setStatus(421);
                callback.succeeded();
                return;
            }
            try (var in = local.call(Call.parse(request.getHeaders().get("X-Stash-Call")), Content.Source.asInputStream(request))) {
                var out = Content.Sink.asOutputStream(response);
                if (in instanceof ByteArrayInputStream) {
                    out.write(in.readAllBytes());
                } else {
                    byte[] buf = new byte[131072];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                    }
                }
                out.close();
                callback.succeeded();
            } catch (Exception e) {
                if (response.isCommitted()) {
                    callback.failed(e);
                } else {
                    response.setStatus(503);
                    callback.succeeded();
                }
            }
        }
    }
}
