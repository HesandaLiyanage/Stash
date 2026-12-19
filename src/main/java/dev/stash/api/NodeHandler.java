package dev.stash.api;

import dev.stash.api.actions.BucketActions;
import dev.stash.api.actions.ObjectActions;
import dev.stash.api.error.ErrorHandler;
import dev.stash.api.error.S3Exception;
import dev.stash.api.routing.Router;
import dev.stash.api.routing.S3Request;
import dev.stash.erasure.ErasureStore;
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
 * Entry point for every HTTP request: route it and hand it to the matching action.
 * Any failure goes to {@link ErrorHandler}.
 * Contract of handle(): return true = "I took this request", and then the callback MUST be
 * completed (succeeded or failed) exactly once, or the client waits forever.
 */
public final class NodeHandler extends Handler.Abstract {

    private static final Logger LOG = LoggerFactory.getLogger(NodeHandler.class);

    private final dev.stash.cluster.Coordinator cluster;
    private final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(64);
    private final BucketActions buckets;
    private final ObjectActions objects;

    public NodeHandler(dev.stash.storage.Store store) {
        cluster = store instanceof dev.stash.cluster.Coordinator c ? c : null;
        this.buckets = new BucketActions(store);
        this.objects = new ObjectActions(store);
    }

    @Override
    public boolean handle(Request request, Response response, Callback callback) {
        String path = request.getHttpURI().getPath();

        if (cluster!=null && path.startsWith("/internal/")) {
            cluster.internal(request,response,callback);
            return true;
        }
        if (cluster!=null && path.equals("/metrics")) {
            Content.Sink.write(response,true,cluster.metrics(),callback);
            return true;
        }
        if ("/health".equals(path) && HttpMethod.GET.is(request.getMethod())) {
            if (cluster!=null) response.getHeaders().put("X-Stash-Node",cluster.nodeId());
            response.setStatus(cluster==null || cluster.healthy() ? 200 : 503);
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
            if (!permits.tryAcquire()) {
                answered = ErrorHandler.handle(new S3Exception(503,"SlowDown","Busy"), request,response,callback);
            } else {
                try { answered = handleS3(request, response, callback, path, query); }
                finally { permits.release(); }
            }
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
     * Routes the request and runs its action. Failures are not handled here: they all go to ErrorHandler.
     *
     * @return false if the client went away, so there was nobody to answer
     */
    private boolean handleS3(Request request, Response response, Callback callback, String path, String query) {
        try {
            response.getHeaders().put("x-amz-request-id",java.util.UUID.randomUUID().toString());
            if (request.getHeaders().size()>100) throw new S3Exception(400,"InvalidRequest","Too many headers");
            if (cluster!=null || System.getenv("AWS_SECRET_ACCESS_KEY")!=null) SigV4.verify(request);
            S3Request s3 = Router.route(request.getMethod(), path, query);
            LOG.info("   routed: {}  bucket={}  key={}", s3.action().s3Name, s3.bucket(), String.valueOf(s3.key()).replaceAll("[\\p{Cntrl}]","?"));
            switch (s3.action()) {
                case LIST_BUCKETS -> buckets.listBuckets(response, callback);
                case HEAD_BUCKET -> buckets.head(s3,response,callback);
                case CREATE_BUCKET -> buckets.create(s3, response, callback);
                case DELETE_BUCKET -> buckets.delete(s3, response, callback);
                case LIST_OBJECTS -> buckets.listObjects(s3, response, callback);
                case PUT_OBJECT -> objects.put(s3, request, response, callback);
                case GET_OBJECT -> objects.get(s3, request, response, callback);
                case HEAD_OBJECT -> objects.head(s3, response, callback);
                case DELETE_OBJECT -> objects.delete(s3, response, callback);
                case CREATE_MULTIPART, UPLOAD_PART, COMPLETE_MULTIPART, ABORT_MULTIPART, LIST_PARTS -> {
                    if (cluster==null) throw new S3Exception(501,"NotImplemented","Requires cluster mode.");
                    new dev.stash.api.actions.Multipart(cluster).handle(s3,request,response,callback);
                }
                case UNKNOWN -> throw new S3Exception(HttpStatus.NOT_IMPLEMENTED_501, "NotImplemented",
                        "This operation is not implemented yet.");
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return ErrorHandler.handle(e, request, response, callback);
        }
    }
}
