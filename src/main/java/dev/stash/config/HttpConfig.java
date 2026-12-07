package dev.stash.config;

/**
 * The {@code http:} section of the yaml: timing knobs an operator may tune.
 * S3-compatibility settings (URI rules, header size) are fixed in code, not here.
 *
 * @param idleTimeoutSeconds how long a silent connection stays open. Must be longer than
 *                           HAProxy's own idle timeouts so HAProxy always closes first.
 * @param stopTimeoutSeconds on shutdown, how long in-flight requests get to finish.
 *                           Keep below Docker's 10 s stop grace period.
 */
public record HttpConfig(int idleTimeoutSeconds, int stopTimeoutSeconds) {

    public HttpConfig {
        if (idleTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("http.idleTimeoutSeconds must be > 0, got " + idleTimeoutSeconds);
        }
        if (stopTimeoutSeconds < 0) {
            throw new IllegalArgumentException("http.stopTimeoutSeconds must be >= 0, got " + stopTimeoutSeconds);
        }
    }
}
