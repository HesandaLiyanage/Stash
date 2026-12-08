package dev.stash.api;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

/**
 * Entry point for every HTTP request.
 * Contract of handle(): return true = "I took this request", and then the callback MUST be
 * completed (succeeded or failed) exactly once, or the client waits forever.
 */
public final class NodeHandler extends Handler.Abstract {

    @Override
    public boolean handle(Request request, Response response, Callback callback) {
        String path = request.getHttpURI().getPath();

        if ("/health".equals(path) && HttpMethod.GET.is(request.getMethod())) {
            response.setStatus(HttpStatus.OK_200);
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain; charset=utf-8");
            // last=true: this is the whole body; Jetty completes the callback once it is written.
            Content.Sink.write(response, true, "OK", callback);
            return true;
        }

        S3Request s3;
        try {
            s3 = Router.route(request.getMethod(), path, request.getHttpURI().getQuery());
        } catch (IllegalArgumentException e) {
            return sendError(response, callback, HttpStatus.BAD_REQUEST_400, "InvalidURI",
                    "Couldn't parse the specified URI.", path);
        }

        // No action is implemented yet; name the one we recognised so routing can be checked.
        String message = s3.action() == Action.UNKNOWN
                ? "This operation is not implemented yet."
                : s3.action().s3Name + " is not implemented yet.";
        return sendError(response, callback, HttpStatus.NOT_IMPLEMENTED_501, "NotImplemented", message, path);
    }

    private static boolean sendError(Response response, Callback callback, int status,
                                     String code, String message, String resource) {
        response.setStatus(status);
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/xml");
        Content.Sink.write(response, true, s3Error(code, message, resource), callback);
        return true;
    }

    /** S3-style error body. The path comes from the client, so it must be escaped. */
    private static String s3Error(String code, String message, String resource) {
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
