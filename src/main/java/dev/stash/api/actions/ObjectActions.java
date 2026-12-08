package dev.stash.api.actions;

import dev.stash.api.body.AwsChunkedInputStream;
import dev.stash.api.routing.S3Request;
import dev.stash.storage.LocalStore;
import dev.stash.storage.ObjectMeta;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * HTTP side of object operations: headers and streaming in, store call, headers and streaming out.
 * On success each method completes the callback; on failure it throws and NodeHandler turns the
 * exception into an S3 error. Requests run on virtual threads, so blocking streams are fine here.
 */
public final class ObjectActions {

    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

    private final LocalStore store;

    public ObjectActions(LocalStore store) {
        this.store = store;
    }

    /** PUT /bucket/key */
    public void put(S3Request s3, Request request, Response response, Callback callback) throws IOException {
        HttpFields headers = request.getHeaders();
        InputStream body = Content.Source.asInputStream(request);
        if (AwsChunkedInputStream.isAwsChunked(headers.get(HttpHeader.CONTENT_ENCODING), headers.get("x-amz-content-sha256"))) {
            body = new AwsChunkedInputStream(body);
        }
        String contentType = headers.get(HttpHeader.CONTENT_TYPE);

        ObjectMeta meta = store.put(s3.bucket(), s3.key(),
                contentType == null ? DEFAULT_CONTENT_TYPE : contentType, body);

        response.setStatus(HttpStatus.OK_200);
        response.getHeaders().put(HttpHeader.ETAG, quoted(meta.etag()));
        callback.succeeded();
    }

    /** GET /bucket/key */
    public void get(S3Request s3, Response response, Callback callback) throws IOException {
        LocalStore.StoredObject object = store.get(s3.bucket(), s3.key());
        try (InputStream in = object.body()) {
            response.setStatus(HttpStatus.OK_200);
            putObjectHeaders(response, object.meta());
            // Closing the output stream sends the last chunk of the response.
            try (OutputStream out = Content.Sink.asOutputStream(response)) {
                in.transferTo(out);
            }
        }
        callback.succeeded();
    }

    /** HEAD /bucket/key: the same headers as GET, no body. */
    public void head(S3Request s3, Response response, Callback callback) throws IOException {
        ObjectMeta meta = store.head(s3.bucket(), s3.key());
        response.setStatus(HttpStatus.OK_200);
        putObjectHeaders(response, meta);
        callback.succeeded();
    }

    /** DELETE /bucket/key */
    public void delete(S3Request s3, Response response, Callback callback) throws IOException {
        store.delete(s3.bucket(), s3.key());
        response.setStatus(HttpStatus.NO_CONTENT_204);
        callback.succeeded();
    }

    private static void putObjectHeaders(Response response, ObjectMeta meta) {
        HttpFields.Mutable headers = response.getHeaders();
        headers.put(HttpHeader.CONTENT_LENGTH, meta.size());
        headers.put(HttpHeader.CONTENT_TYPE, meta.contentType());
        headers.put(HttpHeader.ETAG, quoted(meta.etag()));
        headers.put(HttpHeader.LAST_MODIFIED,
                DateTimeFormatter.RFC_1123_DATE_TIME.format(meta.lastModified().atOffset(ZoneOffset.UTC)));
    }

    /** HTTP sends ETags inside double quotes. */
    private static String quoted(String etag) {
        return "\"" + etag + "\"";
    }
}
