package dev.stash.api.error;

import org.eclipse.jetty.io.QuietException;

import java.io.IOException;

/**
 * The client hung up or stalled: reading its request body or writing our reply failed.
 * Normal life (a phone loses Wi-Fi), not a server fault: logged quietly, never answered.
 * Only {@link dev.stash.api.body.ClientStreams} creates it, so a disk error can never pass as one.
 * It extends IOException so LocalStore's undo steps treat it like any other failed upload,
 * and it is a Jetty QuietException so Jetty adds no log line of its own.
 */
public final class ClientGoneException extends IOException implements QuietException {

    public ClientGoneException(IOException cause) {
        super(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(), cause);
    }
}
