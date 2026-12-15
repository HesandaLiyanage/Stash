package dev.stash.storage.error;

import java.io.IOException;

/** An object's label (its "meta" file) can't be read: a field is missing, malformed, or not UTF-8. */
public final class CorruptLabelException extends IOException {

    public CorruptLabelException(String detail) {
        super("corrupt label: " + detail);
    }
}
