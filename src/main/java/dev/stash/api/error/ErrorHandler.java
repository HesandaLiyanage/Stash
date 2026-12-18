package dev.stash.api.error;

import dev.stash.storage.error.StorageException;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The one place that turns a failed request into a reply and a log line. Actions and the store only throw;
 * nothing else logs a failure or answers one. Every failure is one of three kinds:
 *
 * <table>
 *   <tr><th>kind</th><th>exceptions</th><th>reply</th><th>log</th></tr>
 *   <tr><td>client mistake</td><td>S3Exception, StorageException, ChunkFormatException</td><td>4xx</td><td>INFO</td></tr>
 *   <tr><td>client gone</td><td>ClientGoneException</td><td>none, connection aborted</td><td>INFO, no stack trace</td></tr>
 *   <tr><td>our fault</td><td>anything else</td><td>500, or a cut connection once the reply started</td><td>ERROR + stack trace</td></tr>
 * </table>
 *
 * A failed undo step is attached to the original exception as "suppressed". For the quiet kinds it is logged
 * here at ERROR on its own, because a disk problem must never hide behind an INFO line.
 */
public final class ErrorHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ErrorHandler.class);

    private ErrorHandler() {
    }

    /**
     * Completes the callback for a failed request.
     *
     * @return false if the client went away, so there was nobody to answer
     */
    public static boolean handle(Exception failure, Request request, Response response, Callback callback) {
        if (response.isCommitted() && failure instanceof S3Exception) {
            callback.failed(failure);
            return true;
        }
        return switch (failure) {
            case S3Exception e -> clientMistake(e, e, e.code() + " (" + e.getMessage() + ")", request, response, callback);
            case StorageException e -> clientMistake(e, S3Error.of(e), e.getMessage(), request, response, callback);
            case ChunkFormatException e -> clientMistake(e, new S3Exception(HttpStatus.BAD_REQUEST_400, "IncompleteBody",
                    "The request body is not valid aws-chunked data."), e.getMessage(), request, response, callback);
            case ClientGoneException e -> {
                LOG.info("   client went away: {}", e.getMessage());
                logCleanupFailures(e);
                // AbortException: close the connection without Jetty writing an error page to it.
                callback.failed(new Request.Handler.AbortException(e));
                yield false;
            }
            default -> {
                LOG.error("{} {} failed", request.getMethod(), request.getHttpURI().getPath(), failure);
                if (response.isCommitted()) {
                    callback.failed(failure);   // the reply has started: cut the connection so it can't look complete
                } else {
                    reply(new S3Exception(HttpStatus.INTERNAL_SERVER_ERROR_500, "InternalError",
                            "We encountered an internal error. Please try again."), request, response, callback);
                }
                yield true;
            }
        };
    }

    private static boolean clientMistake(Exception original, S3Exception error, String detail,
                                         Request request, Response response, Callback callback) {
        LOG.info("   refused: {}", detail);
        logCleanupFailures(original);
        reply(error, request, response, callback);
        return true;
    }

    private static void reply(S3Exception error, Request request, Response response, Callback callback) {
        if (HttpMethod.HEAD.is(request.getMethod())) {
            // HEAD responses have no body, so only the status tells the client what went wrong.
            response.setStatus(error.status());
            callback.succeeded();
        } else {
            S3Error.send(response, callback, error.status(), error.code(), error.getMessage(),
                    request.getHttpURI().getPath());
        }
    }

    private static void logCleanupFailures(Throwable failure) {
        for (Throwable cleanup : failure.getSuppressed()) {
            LOG.error("   undo step failed too", cleanup);
        }
    }
}
