package dev.stash.node;

import dev.stash.api.NodeHandler;
import dev.stash.cluster.Coordinator;
import dev.stash.config.StashConfig;
import dev.stash.erasure.ErasureStore;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.GracefulHandler;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.util.concurrent.Executors;

/**
 * One Stash node. Owns the HTTP server and this node's erasure-coded storage (6 disk folders); later also cluster components.
 * Real runs: one Node per JVM. Tests: as many as needed in one JVM.
 */
public final class Node {

    private final StashConfig config;
    private final Server server;
    private final ServerConnector connector;
    private final dev.stash.storage.Store store;
    public Coordinator cluster() { return (Coordinator)store; }

    public Node(StashConfig config) {
        this(config, System.getenv("STASH_PEERS")==null ? null :
                java.util.List.of(System.getenv("STASH_PEERS").split(",")), System.getenv("STASH_INTERNAL_SECRET"));
    }

    public Node(StashConfig config, java.util.List<String> peers, String token) {
        this.config = config;

        // Jetty keeps a few platform threads for accepting connections and
        // runs each request on its own virtual thread, so blocking I/O in a handler is cheap.
    
        QueuedThreadPool threads = new QueuedThreadPool();
        threads.setName("node-" + config.node().id());
        // Named "node-a-1", "node-a-2", ...: every log line shows which node and which request wrote it.
        threads.setVirtualThreadsExecutor(Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("node-" + config.node().id() + "-", 1).factory()));
        this.server = new Server(threads);

        // Fixed S3-compatibility settings (not in yaml):
        HttpConfiguration http = new HttpConfiguration();
        http.setRequestHeaderSize(32768);
        http.setUriCompliance(UriCompliance.UNSAFE); // S3 keys may contain "..", "//", "%2F"; keys never become file paths
        http.setSendServerVersion(false);            // don't advertise the Jetty version

        this.connector = new ServerConnector(server, new HttpConnectionFactory(http));
        connector.setPort(config.node().port());
        connector.setIdleTimeout(config.http().idleTimeoutSeconds() * 1000L);
        server.addConnector(connector);

        // GracefulHandler tracks in-flight requests so stop() can wait for them (up to stopTimeout).
        this.store = peers==null ? new ErasureStore(config.node().dataDir()) :
                new Coordinator(config.node().dataDir(),config.node().id(),peers,token);
        server.setHandler(new GracefulHandler(new NodeHandler(store)));
        server.setStopTimeout(config.http().stopTimeoutSeconds() * 1000L);
        server.setStopAtShutdown(true); // Ctrl+C / docker stop shuts Jetty down cleanly
    }

    /** Cleans up after a crash first, then opens the port: no request can see a half-finished write. */
    public void start() throws Exception {
        store.recover();
        server.start();
        if (store instanceof Coordinator c) c.start();
    }

    public void stop() throws Exception {
        if (store instanceof Coordinator c) c.close();
        server.stop();
    }

    /** Blocks the calling thread until the server stops. */
    public void join() throws InterruptedException {
        server.join();
    }

    /** The real port; differs from the configured port when that is 0 (OS picks a free one). */
    public int port() {
        return connector.getLocalPort();
    }

    public StashConfig config() {
        return config;
    }
}
