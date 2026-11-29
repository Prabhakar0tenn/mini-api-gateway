package com.prabhakar.gateway.ratelimit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import com.prabhakar.gateway.common.TimeSource;

/**
 * Token bucket: every key owns a bucket that holds up to {@code capacity} tokens and gets
 * {@code refillPerSecond} new tokens every second. A request costs one token.
 * Allows short bursts (up to capacity) while limiting the long-run rate to refillPerSecond.
 *
 * Lock-free design: a bucket's state is an IMMUTABLE object (tokens + time of last refill) held in an
 * AtomicReference. To take a token a thread computes the new state and installs it with compareAndSet.
 * If another thread changed the state in between, the CAS fails and we simply recompute and retry.
 * No thread ever waits for a lock, and two threads can never both spend the same token.
 */
public class TokenBucketRateLimiter implements RateLimiter {

    /** Immutable snapshot. A new object is created for every change, which also rules out the ABA problem. */
    private record BucketState(double tokens, long lastRefillNanos) {
    }

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final long capacity;
    private final double refillPerSecond;
    private final TimeSource time;

    // ConcurrentHashMap: many threads look up / create buckets at once without a global lock.
    private final ConcurrentHashMap<String, AtomicReference<BucketState>> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(long capacity, double refillPerSecond, TimeSource time) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        if (refillPerSecond <= 0) {
            throw new IllegalArgumentException("refillPerSecond must be > 0");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.time = time;
    }

    @Override
    public RateLimitResult tryAcquire(String key) {
        // computeIfAbsent is atomic: if two threads race for a new key, only one bucket is created.
        AtomicReference<BucketState> bucket = buckets.computeIfAbsent(key,
                k -> new AtomicReference<>(new BucketState(capacity, time.nanoTime())));

        while (true) {
            BucketState current = bucket.get();
            long now = time.nanoTime();

            // "Lazy" refill: no background thread adds tokens. We compute what WOULD have been added
            // since the last refill at the moment someone asks. Cheap, and idle keys cost no CPU.
            double tokens = refilled(current, now);

            if (tokens < 1.0) {
                // Rejecting does not change state, so no CAS is needed (and failed requests stay cheap).
                long retryAfter = (long) Math.ceil((1.0 - tokens) / refillPerSecond);
                return RateLimitResult.rejected(capacity, Math.max(1, retryAfter));
            }

            BucketState next = new BucketState(tokens - 1.0, now);
            if (bucket.compareAndSet(current, next)) {
                return RateLimitResult.allowed(capacity, (long) Math.floor(next.tokens()));
            }
            // CAS failed: another thread updated the bucket first. Loop and try again with fresh state.
        }
    }

    @Override
    public int removeIdleKeys() {
        long now = time.nanoTime();
        int before = buckets.size();
        // A bucket that has refilled to capacity is identical to a brand-new bucket, so deleting it
        // loses no information. computeIfPresent makes the check-and-remove atomic for that map entry.
        // Tiny accepted race: a thread that fetched the old bucket a microsecond earlier may spend one
        // token on the removed object; the key then just starts over with a full bucket.
        buckets.forEach((key, bucket) ->
                buckets.computeIfPresent(key, (k, b) -> refilled(b.get(), now) >= capacity ? null : b));
        return before - buckets.size();
    }

    @Override
    public int trackedKeys() {
        return buckets.size();
    }

    private double refilled(BucketState state, long nowNanos) {
        // max(0, ...) protects against a reader whose "now" is slightly older than lastRefillNanos.
        double elapsedSeconds = Math.max(0L, nowNanos - state.lastRefillNanos()) / NANOS_PER_SECOND;
        return Math.min(capacity, state.tokens() + elapsedSeconds * refillPerSecond);
    }
}
