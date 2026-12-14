package dev.stash.api;

import dev.stash.api.actions.BucketActions;
import dev.stash.api.actions.ObjectActions;
import dev.stash.api.body.AwsChunkedInputStream;
import dev.stash.api.error.S3Error;
import dev.stash.api.error.S3Exception;
import dev.stash.api.routing.Router;
import dev.stash.api.routing.S3Request;
import dev.stash.storage.LocalStore;
import dev.stash.storage.StorageException;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * Entry point for every HTTP request: route it, hand it to the matching action, and turn failures into
 * S3 errors.
 * Contract of handle(): return true = "I took this request", and then the callback MUST be
 * completed (succeeded or failed) exactly once, or the client waits forever.
 */
public final class NodeHandler extends Handler.Abstract {

    private static final Logger LOG = LoggerFactory.getLogger(NodeHandler.class);

    private final BucketActions buckets;
    private final ObjectActions objects;

    public NodeHandler(LocalStore store) {
        this.buckets = new BucketActions(store);
        this.objects = new ObjectActions(store);
    }

    @Override
    public boolean handle(Request request, Response response, Callback callback) {
        String path = request.getHttpURI().getPath();

        if ("/health".equals(path) && HttpMethod.GET.is(request.getMethod())) {
            response.setStatus(HttpStatus.OK_200);
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain; charset=utf-8");
            // last=true: this is the whole body; Jetty completes the callback once it is written.
            Content.Sink.write(response, true, "OK", callback);
            return true;   // health checks run every 2 s per HAProxy, so they are not logged
        }

        // One line when the request arrives and one when it is answered; the steps in between log themselves.
        String query = request.getHttpURI().getQuery();
        LOG.info("<- {} {}", request.getMethod(), query == null ? path : path + "?" + query);
        long start = System.nanoTime();
        try {
            handleS3(request, response, callback, path, query);
        } finally {
            LOG.info("-> {} ({} ms)", response.getStatus(), (System.nanoTime() - start) / 1_000_000);
        }
        return true;
    }

    private void handleS3(Request request, Response response, Callback callback, String path, String query) {
        S3Request s3;
        try {
            s3 = Router.route(request.getMethod(), path, query);
        } catch (IllegalArgumentException e) {
            LOG.info("   routed: bad URI ({})", e.getMessage());
            S3Error.send(response, callback, HttpStatus.BAD_REQUEST_400, "InvalidURI",
                    "Couldn't parse the specified URI.", path);
            return;
        }
        LOG.info("   routed: {}  bucket={}  key={}", s3.action().s3Name, s3.bucket(), s3.key());

        try {
            switch (s3.action()) {
                case LIST_BUCKETS -> buckets.listBuckets(response, callback);
                case CREATE_BUCKET -> buckets.create(s3, response, callback);
                case DELETE_BUCKET -> buckets.delete(s3, response, callback);
                case LIST_OBJECTS -> buckets.listObjects(s3, response, callback);
                case PUT_OBJECT -> objects.put(s3, request, response, callback);
                case GET_OBJECT -> objects.get(s3, response, callback);
                case HEAD_OBJECT -> objects.head(s3, response, callback);
                case DELETE_OBJECT -> objects.delete(s3, response, callback);
                case UNKNOWN -> S3Error.send(response, callback, HttpStatus.NOT_IMPLEMENTED_501, "NotImplemented",
                        "This operation is not implemented yet.", path);
            }
        } catch (StorageException e) {
            LOG.info("   refused: {}", e.getMessage());
            if (HttpMethod.HEAD.is(request.getMethod())) {
                sendStatusOnly(response, callback, S3Error.status(e));
            } else {
                S3Error.send(response, callback, e, path);
            }
        } catch (S3Exception e) {
            LOG.info("   refused: {} ({})", e.code(), e.getMessage());
            if (HttpMethod.HEAD.is(request.getMethod())) {
                sendStatusOnly(response, callback, e.status());
            } else {
                S3Error.send(response, callback, e.status(), e.code(), e.getMessage(), path);
            }
        } catch (AwsChunkedInputStream.ChunkFormatException e) {
            LOG.info("   refused: {}", e.getMessage());
            S3Error.send(response, callback, HttpStatus.BAD_REQUEST_400, "IncompleteBody",
                    "The request body is not valid aws-chunked data.", path);
        } catch (IOException | RuntimeException e) {
            LOG.warn("{} {} failed", request.getMethod(), path, e);
            if (response.isCommitted()) {
                callback.failed(e);   // headers already sent: all we can do is cut the connection
            } else {
                S3Error.send(response, callback, HttpStatus.INTERNAL_SERVER_ERROR_500, "InternalError",
                        "We encountered an internal error. Please try again.", path);
            }
        }
    }

    /** HEAD responses have no body, so only the status tells the client what went wrong. */
    private static void sendStatusOnly(Response response, Callback callback, int status) {
        response.setStatus(status);
        callback.succeeded();
    }
}
