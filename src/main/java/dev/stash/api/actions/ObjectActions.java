package dev.stash.api.actions;

import dev.stash.api.body.ClientStreams;
import dev.stash.api.error.ClientGoneException;
import dev.stash.storage.error.CorruptObjectException;
import dev.stash.api.routing.S3Request;
import dev.stash.api.upload.UploadRequest;
import dev.stash.erasure.ErasureStore;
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

    private final dev.stash.storage.Store store;

    public ObjectActions(dev.stash.storage.Store store) {
        this.store = store;
    }

    /** PUT /bucket/key */
    public void put(S3Request s3, Request request, Response response, Callback callback) throws IOException {
        HttpFields headers = request.getHeaders();
        // Header checks first: a refused upload is answered before the client sends its body.
        UploadRequest upload = UploadRequest.from(headers);
        InputStream body = upload.body(ClientStreams.watch(Content.Source.asInputStream(request)),request);
        String contentType = headers.get(HttpHeader.CONTENT_TYPE);

        String type = contentType == null ? DEFAULT_CONTENT_TYPE : contentType;
        ObjectMeta meta = store instanceof dev.stash.cluster.Coordinator c
                ? c.put(s3.bucket(),s3.key(),type,body,metadata(headers),null,"")
                : store.put(s3.bucket(),s3.key(),type,body);

        response.setStatus(HttpStatus.OK_200);
        response.getHeaders().put(HttpHeader.ETAG, quoted(meta.etag()));
        callback.succeeded();
    }

    /**
     * GET /bucket/key
     * The reply is closed only after exactly meta.size() bytes went out: closing tells Jetty "complete".
     * On any failure the reply stays open and NodeHandler fails the callback, which cuts the connection,
     * so the client sees a broken download, never a short one that looks finished.
     */
    public void get(S3Request s3, Request request, Response response, Callback callback) throws IOException {
        String range = request.getHeaders().get("Range");
        ErasureStore.StoredObject object = store instanceof dev.stash.cluster.Coordinator c
                ? c.range(s3.bucket(),s3.key(),range) : store.get(s3.bucket(),s3.key());
        try (InputStream in = object.body()) {
            var slice = ByteRange.parse(range,object.meta().size());
            if (!(store instanceof dev.stash.cluster.Coordinator)) in.skipNBytes(slice.first());
            response.setStatus(range==null ? 200 : 206);
            putObjectHeaders(response, object.meta());
            if (range!=null) {
                response.getHeaders().put("Content-Range","bytes "+slice.first()+"-"+slice.last()+"/"+object.meta().size());
                response.getHeaders().put(HttpHeader.CONTENT_LENGTH,slice.length());
            }
            OutputStream out = ClientStreams.watch(Content.Sink.asOutputStream(response));
            copyExactly(in, out, slice.length());
            out.close();
        }
        callback.succeeded();
    }

    /**
     * Not error handling: this replaces {@code in.transferTo(out)}, which stops quietly when the file ends
     * early and so makes a short file look complete. Counting tells us the file is at fault before the socket
     * is touched. It only throws; ErrorHandler handles. Disk read failures stay plain IOExceptions (our fault);
     * write failures arrive as ClientGoneException from ClientStreams.
     */
    private static void copyExactly(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buffer = new byte[(int) Math.min(256 * 1024, Math.max(1L, size))];
        long left = size;
        while (left > 0) {
            int n = in.read(buffer, 0, (int) Math.min(buffer.length, left));
            if (n < 0) {
                throw new CorruptObjectException("data file ended " + left + " bytes early (label says " + size + ")");
            }
            out.write(buffer, 0, n);
            left -= n;
        }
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

    static java.util.Map<String,String> metadata(HttpFields headers) {
        var map = new java.util.HashMap<String,String>();
        for (var field : headers) {
            String name = field.getName().toLowerCase(java.util.Locale.ROOT);
            if (name.startsWith("x-amz-meta-")) map.put(name,field.getValue());
        }
        return map;
    }

    private static void putObjectHeaders(Response response, ObjectMeta meta) {
        HttpFields.Mutable headers = response.getHeaders();
        meta.headers().forEach(headers::put);
        headers.put("Accept-Ranges","bytes");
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
