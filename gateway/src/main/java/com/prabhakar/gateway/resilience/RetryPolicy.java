package com.prabhakar.gateway.resilience;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongUnaryOperator;

/**
 * Decides WHETHER a failed request may be tried again and HOW LONG to wait first.
 *
 * Backoff: the waiting limit doubles every attempt (initial, 2x, 4x ... up to a maximum), and the real wait is a
 * random value between 0 and that limit ("full jitter"). Without jitter, all clients that failed together
 * would retry together and hit the recovering backend as one synchronized wave (thundering herd).
 */
public class RetryPolicy {

    // Only methods that are safe to repeat. Retrying POST could create two orders, charge twice, etc.
    private static final Set<String> IDEMPOTENT_METHODS = Set.of("GET", "HEAD", "PUT", "DELETE");

    private final int maxAttempts;
    private final Duration initialBackoff;
    private final double multiplier;
    private final Duration maxBackoff;
    private final LongUnaryOperator randomBelow;

    public RetryPolicy(int maxAttempts, Duration initialBackoff, double multiplier, Duration maxBackoff) {
        // ThreadLocalRandom.current() must be called in the thread that uses it, so it is looked up on every call.
        // It also avoids a shared lock between request threads.
        this(maxAttempts, initialBackoff, multiplier, maxBackoff,
                bound -> ThreadLocalRandom.current().nextLong(bound));
    }

    /** @param randomBelow returns a number in [0, bound). Tests replace it to make the "random" wait predictable. */
    public RetryPolicy(int maxAttempts, Duration initialBackoff, double multiplier, Duration maxBackoff,
                       LongUnaryOperator randomBelow) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        this.maxAttempts = maxAttempts;
        this.initialBackoff = initialBackoff;
        this.multiplier = multiplier;
        this.maxBackoff = maxBackoff;
        this.randomBelow = randomBelow;
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    public static boolean isIdempotent(String method) {
        return IDEMPOTENT_METHODS.contains(method.toUpperCase());
    }

    /** True if attempt number {@code attemptsMade} (1-based) failed and another attempt is allowed. */
    public boolean canRetry(String method, int attemptsMade) {
        return attemptsMade < maxAttempts && isIdempotent(method);
    }

    /** Upper limit of the wait before retry number {@code attemptsMade} (1 = wait after the first failure). */
    public Duration backoffLimit(int attemptsMade) {
        double limitMillis = initialBackoff.toMillis() * Math.pow(multiplier, attemptsMade - 1);
        return Duration.ofMillis((long) Math.min(limitMillis, maxBackoff.toMillis()));
    }

    /** The actual wait: random between 0 and the limit. */
    public Duration backoff(int attemptsMade) {
        long limit = backoffLimit(attemptsMade).toMillis();
        return Duration.ofMillis(limit <= 0 ? 0 : randomBelow.applyAsLong(limit + 1));
    }
}
