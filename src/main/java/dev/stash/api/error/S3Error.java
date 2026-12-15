package dev.stash.api.error;

import dev.stash.storage.error.StorageException;
import dev.stash.api.xml.Xml;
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

    /** The S3 error matching an expected storage failure. */
    public static S3Exception of(StorageException e) {
        return switch (e.reason()) {
            case INVALID_BUCKET_NAME -> new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidBucketName",
                    "The specified bucket is not valid.");
            case NO_SUCH_BUCKET -> new S3Exception(HttpStatus.NOT_FOUND_404, "NoSuchBucket",
                    "The specified bucket does not exist.");
            case BUCKET_EXISTS -> new S3Exception(HttpStatus.CONFLICT_409, "BucketAlreadyOwnedByYou",
                    "Your previous request to create the named bucket succeeded and you already own it.");
            case BUCKET_NOT_EMPTY -> new S3Exception(HttpStatus.CONFLICT_409, "BucketNotEmpty",
                    "The bucket you tried to delete is not empty.");
            case NO_SUCH_KEY -> new S3Exception(HttpStatus.NOT_FOUND_404, "NoSuchKey",
                    "The specified key does not exist.");
            case KEY_TOO_LONG -> new S3Exception(HttpStatus.BAD_REQUEST_400, "KeyTooLongError",
                    "Your key is too long.");
        };
    }

    private static String body(String code, String message, String resource) {
        StringBuilder xml = new StringBuilder(Xml.HEADER).append("<Error>");
        Xml.element(xml, "Code", code);
        Xml.element(xml, "Message", message);
        Xml.element(xml, "Resource", resource);
        return xml.append("</Error>").toString();
    }
}
