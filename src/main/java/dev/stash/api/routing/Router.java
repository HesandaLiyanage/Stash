package dev.stash.api.routing;

import dev.stash.api.error.S3Exception;
import org.eclipse.jetty.http.HttpStatus;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Turns method + raw path + raw query into an {@link S3Request}.
 * Path-style addressing only: /bucket/key.
 *
 * Safety rule: a query parameter we do not know makes the action UNKNOWN. Otherwise, for example,
 * "PUT /b/k?partNumber=1" (a multipart upload part) would be mistaken for a plain PutObject.
 */
public final class Router {

    /** Added by newer AWS SDKs to every request, naming the operation. Carries no meaning for us. */
    private static final String X_ID = "x-id";

    /** Parameters of ListObjectsV2 that the AWS CLI and SDKs send. */
    private static final Set<String> LIST_PARAMS = Set.of(X_ID,
            "list-type", "prefix", "delimiter", "max-keys", "encoding-type",
            "continuation-token", "start-after", "fetch-owner");

    private static final Set<String> NO_PARAMS = Set.of(X_ID);

    private Router() {
    }

    /**
     * @param rawPath  path exactly as sent, still percent-encoded, e.g. "/photos/cat%20pic.jpg"
     * @param rawQuery query exactly as sent, without "?", or null
     * @throws S3Exception InvalidURI if the path or query holds a broken percent code
     */
    public static S3Request route(String method, String rawPath, String rawQuery) {
        // Split on the raw "/" before decoding, so an encoded "%2F" stays inside the key.
        String path = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        String bucket = null;
        String key = null;
        if (!path.isEmpty()) {
            int slash = path.indexOf('/');
            if (slash < 0) {
                bucket = decode(path);
            } else {
                bucket = decode(path.substring(0, slash));
                String rest = path.substring(slash + 1);
                key = rest.isEmpty() ? null : decode(rest);   // "/photos/" is the bucket itself
            }
        }
        Map<String, String> query = parseQuery(rawQuery);
        return new S3Request(pickAction(method, bucket, key, query), bucket, key, query);
    }

    private static Action pickAction(String method, String bucket, String key, Map<String, String> query) {
        if (bucket == null) {
            return method.equals("GET") && only(query, NO_PARAMS) ? Action.LIST_BUCKETS : Action.UNKNOWN;
        }
        if (key == null) {
            return switch (method) {
                case "HEAD" -> only(query, NO_PARAMS) ? Action.HEAD_BUCKET : Action.UNKNOWN;
                case "PUT" -> only(query, NO_PARAMS) ? Action.CREATE_BUCKET : Action.UNKNOWN;
                case "DELETE" -> only(query, NO_PARAMS) ? Action.DELETE_BUCKET : Action.UNKNOWN;
                // Only v2 ("list-type=2"); the old v1 listing is not supported.
                case "GET" -> only(query, LIST_PARAMS) && "2".equals(query.get("list-type"))
                        ? Action.LIST_OBJECTS : Action.UNKNOWN;
                default -> Action.UNKNOWN;
            };
        }
        if (key.indexOf(0)>=0) throw invalidUri();
        if (query.containsKey("uploads") && only(query,Set.of(X_ID,"uploads")) && method.equals("POST"))
            return Action.CREATE_MULTIPART;
        if (query.containsKey("uploadId")) {
            if (query.containsKey("partNumber") && method.equals("PUT") && only(query,Set.of(X_ID,"uploadId","partNumber")))
                return Action.UPLOAD_PART;
            if (only(query,Set.of(X_ID,"uploadId"))) return switch(method) {
                case "GET" -> Action.LIST_PARTS;
                case "DELETE" -> Action.ABORT_MULTIPART;
                case "POST" -> Action.COMPLETE_MULTIPART;
                default -> Action.UNKNOWN;
            };
        }
        if (!only(query, NO_PARAMS)) {
            return Action.UNKNOWN;
        }
        return switch (method) {
            case "PUT" -> Action.PUT_OBJECT;
            case "GET" -> Action.GET_OBJECT;
            case "HEAD" -> Action.HEAD_OBJECT;
            case "DELETE" -> Action.DELETE_OBJECT;
            default -> Action.UNKNOWN;
        };
    }

    private static boolean only(Map<String, String> query, Set<String> allowed) {
        return allowed.containsAll(query.keySet());
    }

    /** "a=1&b&c=x%20y" -> {a=1, b="", c="x y"}. */
    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                query.put(decode(pair), "");
            } else {
                query.put(decode(pair.substring(0, eq)), decode(pair.substring(eq + 1)));
            }
        }
        return Collections.unmodifiableMap(query);
    }

    /**
     * Percent-decoding as S3 does it: "%XX" becomes byte XX, the bytes are read as UTF-8,
     * and "+" stays "+". (java.net.URLDecoder would turn "+" into a space: a web-form rule,
     * not a URL rule, and it would rename "a+b.jpg" to "a b.jpg".)
     */
    public static String decode(String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(s.length());
        int i = 0;
        while (i < s.length()) {
            int percent = s.indexOf('%', i);
            int end = percent < 0 ? s.length() : percent;
            // Copy the plain text up to the next "%" as UTF-8 (a whole run, so emoji stay intact).
            bytes.writeBytes(s.substring(i, end).getBytes(StandardCharsets.UTF_8));
            if (percent < 0) {
                break;
            }
            if (percent + 2 >= s.length()) {
                throw invalidUri();
            }
            int hi = Character.digit(s.charAt(percent + 1), 16);
            int lo = Character.digit(s.charAt(percent + 2), 16);
            if (hi < 0 || lo < 0) {
                throw invalidUri();
            }
            bytes.write(hi * 16 + lo);
            i = percent + 3;
        }
        try {
            // The strict decoder rejects bytes that are not valid UTF-8 instead of silently replacing them.
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw invalidUri();
        }
    }

    private static S3Exception invalidUri() {
        return new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidURI", "Couldn't parse the specified URI.");
    }
}
