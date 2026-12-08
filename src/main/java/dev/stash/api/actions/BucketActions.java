package dev.stash.api.actions;

import dev.stash.api.routing.S3Request;
import dev.stash.storage.LocalStore;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

import java.io.IOException;

/**
 * HTTP side of bucket operations. On success each method completes the callback;
 * on failure it throws and NodeHandler turns the exception into an S3 error.
 */
public final class BucketActions {

    private final LocalStore store;

    public BucketActions(LocalStore store) {
        this.store = store;
    }

    /** PUT /bucket */
    public void create(S3Request s3, Response response, Callback callback) throws IOException {
        store.createBucket(s3.bucket());
        response.setStatus(HttpStatus.OK_200);
        response.getHeaders().put(HttpHeader.LOCATION, "/" + s3.bucket());
        callback.succeeded();
    }

    /** DELETE /bucket */
    public void delete(S3Request s3, Response response, Callback callback) throws IOException {
        store.deleteBucket(s3.bucket());
        response.setStatus(HttpStatus.NO_CONTENT_204);
        callback.succeeded();
    }
}
