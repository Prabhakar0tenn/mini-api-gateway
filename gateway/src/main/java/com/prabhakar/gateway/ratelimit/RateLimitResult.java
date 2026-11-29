package com.prabhakar.gateway.ratelimit;

/**
 * Outcome of one rate-limit check.
 *
 * @param allowed           true if the request may proceed
 * @param limit             the configured maximum (for the X-RateLimit-Limit header)
 * @param remaining         how many more requests could be allowed right now (X-RateLimit-Remaining)
 * @param retryAfterSeconds when rejected: how long the client should wait (Retry-After); 0 when allowed
 */
public record RateLimitResult(boolean allowed, long limit, long remaining, long retryAfterSeconds) {

    public static RateLimitResult allowed(long limit, long remaining) {
        return new RateLimitResult(true, limit, remaining, 0);
    }

    public static RateLimitResult rejected(long limit, long retryAfterSeconds) {
        return new RateLimitResult(false, limit, 0, retryAfterSeconds);
    }
}
