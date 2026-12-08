package dev.stash.api.routing;

import java.util.Map;

/**
 * A request after routing: which S3 operation, on which bucket and key.
 *
 * @param bucket decoded bucket name, or null for service-level requests (GET /)
 * @param key    decoded object key, or null for bucket-level requests (GET /photos)
 * @param query  decoded query parameters; a parameter without "=" has value ""
 */
public record S3Request(Action action, String bucket, String key, Map<String, String> query) {
}
