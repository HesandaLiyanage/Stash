package dev.stash.api;

import dev.stash.api.error.ChunkFormatException;
import dev.stash.api.error.ClientGoneException;
import dev.stash.storage.error.StorageException;
import dev.stash.api.actions.BucketActions;
import dev.stash.api.actions.ObjectActions;
import dev.stash.api.body.AwsChunkedInputStream;
import dev.stash.api.error.S3Error;
import dev.stash.api.error.S3Exception;
import dev.stash.api.routing.Router;
import dev.stash.api.routing.S3Request;
import dev.stash.storage.LocalStore;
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
        boolean answered = false;
        try {
            answered = handleS3(request, response, callback, path, query);
        } finally {
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (answered) {
                LOG.info("-> {} ({} ms)", response.getStatus(), ms);
            } else {
                LOG.info("-> client went away ({} ms)", ms);
            }
        }
        return true;
    }

    /**
     * Every failure is one of three kinds, each with its own reply and log level:
     * <ul>
     *   <li>client mistake (StorageException, S3Exception, bad aws-chunked framing): 4xx, INFO;</li>
     *   <li>client gone (ClientGoneException): no reply, the connection is closed, INFO without stack trace;</li>
     *   <li>our fault (any other exception): 500, or a cut connection if the reply has started; ERROR with stack trace.</li>
     * </ul>
     *
     * @return false if the client went away, so there was nobody to answer
     */
    private boolean handleS3(Request request, Response response, Callback callback, String path, String query) {
        S3Request s3;
        try {
            s3 = Router.route(request.getMethod(), path, query);
        } catch (IllegalArgumentException e) {
            LOG.info("   routed: bad URI ({})", e.getMessage());
            S3Error.send(response, callback, HttpStatus.BAD_REQUEST_400, "InvalidURI",
                    "Couldn't parse the specified URI.", path);
            return true;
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
        } catch (ChunkFormatException e) {
            LOG.info("   refused: {}", e.getMessage());
            S3Error.send(response, callback, HttpStatus.BAD_REQUEST_400, "IncompleteBody",
                    "The request body is not valid aws-chunked data.", path);
        } catch (ClientGoneException e) {
            LOG.info("   client went away: {}", e.getMessage());
            callback.failed(e);   // nobody to answer; failing the callback closes the connection
            return false;
        } catch (IOException | RuntimeException e) {
            LOG.error("{} {} failed", request.getMethod(), path, e);
            if (response.isCommitted()) {
                callback.failed(e);   // the reply has started: cut the connection so it can't look complete
            } else {
                S3Error.send(response, callback, HttpStatus.INTERNAL_SERVER_ERROR_500, "InternalError",
                        "We encountered an internal error. Please try again.", path);
            }
        }
        return true;
    }

    /** HEAD responses have no body, so only the status tells the client what went wrong. */
    private static void sendStatusOnly(Response response, Callback callback, int status) {
        response.setStatus(status);
        callback.succeeded();
    }
}
