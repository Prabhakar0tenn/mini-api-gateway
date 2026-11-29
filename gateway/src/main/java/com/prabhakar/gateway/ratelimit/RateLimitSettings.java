package com.prabhakar.gateway.ratelimit;

/**
 * The tunable numbers of the active rate limiter. Immutable: to change limits you create a new settings object.
 *
 * @param capacity        token bucket: maximum burst size
 * @param refillPerSecond token bucket: sustained requests per second
 */
public record RateLimitSettings(RateLimitAlgorithm algorithm, long capacity, double refillPerSecond) {
}
