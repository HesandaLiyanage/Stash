package dev.stash.api.error;

import dev.stash.storage.StorageException;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

/** Sends S3-style XML error responses, the format AWS clients expect. */
public final class S3Error {

    private S3Error() {
    }

    /**
     * Writes the error and completes the callback once it is sent.
     *
     * @param resource the request path; it comes from the client, so it is escaped
     * @return true, so a handler can end with {@code return S3Error.send(...)}
     */
    public static boolean send(Response response, Callback callback, int status,
                               String code, String message, String resource) {
        response.setStatus(status);
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/xml");
        Content.Sink.write(response, true, body(code, message, resource), callback);
        return true;
    }

    /** Sends the S3 error matching a storage failure. */
    public static boolean send(Response response, Callback callback, StorageException e, String resource) {
        return switch (e.reason()) {
            case INVALID_BUCKET_NAME -> send(response, callback, status(e), "InvalidBucketName",
                    "The specified bucket is not valid.", resource);
            case NO_SUCH_BUCKET -> send(response, callback, status(e), "NoSuchBucket",
                    "The specified bucket does not exist.", resource);
            case BUCKET_EXISTS -> send(response, callback, status(e), "BucketAlreadyOwnedByYou",
                    "Your previous request to create the named bucket succeeded and you already own it.", resource);
            case BUCKET_NOT_EMPTY -> send(response, callback, status(e), "BucketNotEmpty",
                    "The bucket you tried to delete is not empty.", resource);
            case NO_SUCH_KEY -> send(response, callback, status(e), "NoSuchKey",
                    "The specified key does not exist.", resource);
        };
    }

    /** HTTP status for a storage failure (HEAD responses carry only the status, no body). */
    public static int status(StorageException e) {
        return switch (e.reason()) {
            case INVALID_BUCKET_NAME -> HttpStatus.BAD_REQUEST_400;
            case NO_SUCH_BUCKET, NO_SUCH_KEY -> HttpStatus.NOT_FOUND_404;
            case BUCKET_EXISTS, BUCKET_NOT_EMPTY -> HttpStatus.CONFLICT_409;
        };
    }

    private static String body(String code, String message, String resource) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Error>"
                + "<Code>" + code + "</Code>"
                + "<Message>" + escapeXml(message) + "</Message>"
                + "<Resource>" + escapeXml(resource) + "</Resource>"
                + "</Error>";
    }

    private static String escapeXml(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
