package dev.stash.api.error;

/**
 * "This request fails with this S3 error." Thrown anywhere in the api layer, including from inside a body
 * stream while the store is reading it; NodeHandler turns it into the XML error response.
 * The message goes to the client, so it must never contain anything but what the client sent us.
 */
public final class S3Exception extends RuntimeException {

    private final int status;
    private final String code;

    public S3Exception(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
