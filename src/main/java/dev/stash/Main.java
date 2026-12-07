package dev.stash;

import dev.stash.config.StashConfig;
import dev.stash.node.Node;

import java.nio.file.Path;

/** Usage: java -jar stash.jar config/node.yaml */
public final class Main {

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: java -jar stash.jar <node.yaml>");
            System.exit(2);
        }
        StashConfig config = StashConfig.load(Path.of(args[0]));
        Node node = new Node(config);
        node.start();
        System.out.println("stash node " + config.node().id() + " listening on port " + node.port()
                + ", data in " + config.node().dataDir().toAbsolutePath());
        node.join();
    }
}
