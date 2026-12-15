package dev.stash.storage.error;

/** An expected storage failure (missing bucket, missing key, ...). The API layer maps each reason to an S3 error. */
public final class StorageException extends RuntimeException {

    public enum Reason {
        INVALID_BUCKET_NAME,
        NO_SUCH_BUCKET,
        BUCKET_EXISTS,
        BUCKET_NOT_EMPTY,
        NO_SUCH_KEY,
        KEY_TOO_LONG
    }

    private final Reason reason;

    public StorageException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
