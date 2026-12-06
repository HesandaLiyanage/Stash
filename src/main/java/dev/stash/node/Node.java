package dev.stash.node;

import dev.stash.api.NodeHandler;
import dev.stash.config.NodeConfig;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.nio.file.Files;
import java.util.concurrent.Executors;

/**
 * One Stash node. Owns the HTTP server; later it will also own storage, erasure and cluster components.
 * Real runs: one Node per JVM. Tests: as many as needed in one JVM.
 */
public final class Node {

    private final NodeConfig config;
    private final Server server;
    private final ServerConnector connector;

    public Node(NodeConfig config) {
        this.config = config;

        // Jetty keeps a few platform threads for accepting connections and
        // runs each request on its own virtual thread, so blocking I/O in a handler is cheap.
        QueuedThreadPool threads = new QueuedThreadPool();
        threads.setName("node-" + config.id());
        threads.setVirtualThreadsExecutor(Executors.newVirtualThreadPerTaskExecutor());

        this.server = new Server(threads);
        this.connector = new ServerConnector(server);
        connector.setPort(config.port());
        server.addConnector(connector);
        server.setHandler(new NodeHandler());
        server.setStopAtShutdown(true);  // Ctrl+C / docker stop shuts Jetty down cleanly
    }

    public void start() throws Exception {
        Files.createDirectories(config.dataDir());
        server.start();
    }

    public void stop() throws Exception {
        server.stop();
    }

    /** Blocks the calling thread until the server stops. */
    public void join() throws InterruptedException {
        server.join();
    }

    /** The real port; differs from config.port() when config.port() is 0 (OS picks a free one). */
    public int port() {
        return connector.getLocalPort();
    }

    public NodeConfig config() {
        return config;
    }
}
