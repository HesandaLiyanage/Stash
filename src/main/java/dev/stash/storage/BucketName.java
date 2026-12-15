package dev.stash.storage;

import dev.stash.storage.error.StorageException;
import java.util.regex.Pattern;

/**
 * S3 bucket naming rules (the subset we need): 3-63 characters, lowercase letters, digits, '.' and '-',
 * starting and ending with a letter or digit, no "..".
 * A bucket name becomes a folder name, so this check is also what keeps "..", "/" and friends off the disk.
 */
public final class BucketName {

    private static final Pattern VALID = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    private BucketName() {
    }

    public static boolean isValid(String name) {
        return name != null && VALID.matcher(name).matches() && !name.contains("..");
    }

    public static void validate(String name) {
        if (!isValid(name)) {
            throw new StorageException(StorageException.Reason.INVALID_BUCKET_NAME,
                    "The specified bucket is not valid: " + name);
        }
    }
}
