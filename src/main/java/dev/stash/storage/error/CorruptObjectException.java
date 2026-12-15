package dev.stash.storage.error;

import java.io.IOException;

/**
 * An object's data on disk doesn't match its label (for example the data file is shorter than the label says).
 * This is a server fault, never the client's: the reply is 500, and phase E healing will repair the object.
 */
public final class CorruptObjectException extends IOException {

    public CorruptObjectException(String message) {
        super("corrupt object: " + message);
    }
}
