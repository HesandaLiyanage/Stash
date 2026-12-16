package dev.stash.erasure.error;

import java.io.IOException;

/**
 * Fewer shards of a block are readable than the codec needs to rebuild it (with 4+2: three or more are lost or bad).
 * The object can't be returned. Never the client's fault.
 */
public final class NotEnoughShardsException extends IOException {

    public NotEnoughShardsException(String message) {
        super(message);
    }
}
