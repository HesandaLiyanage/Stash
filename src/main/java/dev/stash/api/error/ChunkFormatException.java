package dev.stash.api.error;

import java.io.IOException;

/** The upload body is not valid aws-chunked framing: the client's mistake (400 IncompleteBody). */
public final class ChunkFormatException extends IOException {

    public ChunkFormatException(String message) {
        super(message);
    }
}
