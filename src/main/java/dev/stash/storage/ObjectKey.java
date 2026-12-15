package dev.stash.storage;

import dev.stash.storage.error.StorageException;
import java.nio.charset.StandardCharsets;

/**
 * S3 object key rules: at most 1024 bytes of UTF-8. Bytes, not characters: "é" counts as 2.
 * Any other character is allowed, because a key never becomes a file name (LocalStore hashes it).
 */
public final class ObjectKey {

    public static final int MAX_BYTES = 1024;

    private ObjectKey() {
    }

    public static void validate(String key) {
        if (key.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new StorageException(StorageException.Reason.KEY_TOO_LONG,
                    "Key is longer than " + MAX_BYTES + " bytes");
        }
    }
}
