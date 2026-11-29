package com.prabhakar.gateway.ratelimit;

import java.time.Duration;

/**
 * The tunable numbers of the rate limiter. Immutable: to change limits you create a new settings object.
 * All numbers are kept side by side; {@code algorithm} decides which pair is used.
 *
 * @param capacity        token bucket: maximum burst size
 * @param refillPerSecond token bucket: sustained requests per second
 * @param windowLimit     sliding window: maximum requests per window
 * @param window          sliding window: window length
 */
public record RateLimitSettings(RateLimitAlgorithm algorithm, long capacity, double refillPerSecond,
                                long windowLimit, Duration window) {
}
