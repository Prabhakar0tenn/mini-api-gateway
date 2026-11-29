package com.prabhakar.gateway.ratelimit;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import com.prabhakar.gateway.common.TimeSource;

/**
 * Sliding window counter: "at most {@code limit} requests in any window of length {@code window}",
 * approximated with only two counters per key.
 *
 * Time is cut into fixed windows. For each key we remember the count of the CURRENT window and of the
 * PREVIOUS window. The number of requests in the last full window-length is estimated as
 *
 *     estimate = previousCount * (1 - fractionOfCurrentWindowElapsed) + currentCount
 *
 * i.e. the previous window counts less and less as the current one progresses (it "slides" away).
 *
 * Why not a plain fixed window counter? It lets a client send {@code limit} requests at the end of one window
 * and {@code limit} more right after the boundary: 2x the limit within a moment. The weighted estimate removes
 * that spike. It is an approximation (it assumes the previous window's requests were evenly spread) but it needs
 * O(1) memory per key, unlike the exact "sliding window log" that stores every request timestamp.
 *
 * Lock-free like the token bucket: the per-key state is an immutable record updated with compareAndSet.
 */
public class SlidingWindowRateLimiter implements RateLimiter {

    /** Immutable snapshot of one key. windowIndex = which window "current" refers to. */
    private record WindowState(long windowIndex, long previousCount, long currentCount) {
    }

    private static final double EPSILON = 1e-9; // tolerance for floating point rounding

    private final long limit;
    private final long windowNanos;
    private final TimeSource time;

    private final ConcurrentHashMap<String, AtomicReference<WindowState>> windows = new ConcurrentHashMap<>();

    public SlidingWindowRateLimiter(long limit, Duration window, TimeSource time) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        if (window.toNanos() < 1_000_000) {
            throw new IllegalArgumentException("window must be at least 1 ms");
        }
        this.limit = limit;
        this.windowNanos = window.toNanos();
        this.time = time;
    }

    @Override
    public RateLimitResult tryAcquire(String key) {
        AtomicReference<WindowState> ref = windows.computeIfAbsent(key,
                k -> new AtomicReference<>(new WindowState(windowIndex(time.nanoTime()), 0, 0)));

        while (true) {
            WindowState stored = ref.get();
            long now = time.nanoTime();
            WindowState current = rolledTo(stored, windowIndex(now));
            long elapsedInWindow = now - current.windowIndex() * windowNanos;

            double estimate = estimate(current, elapsedInWindow);
            if (estimate + 1 > limit + EPSILON) {
                // Rejected: nothing changes, so no CAS is needed.
                return RateLimitResult.rejected(limit, retryAfterSeconds(current, elapsedInWindow));
            }

            WindowState next = new WindowState(current.windowIndex(), current.previousCount(),
                    current.currentCount() + 1);
            if (ref.compareAndSet(stored, next)) {
                long remaining = (long) Math.floor(limit - (estimate + 1) + EPSILON);
                return RateLimitResult.allowed(limit, Math.max(0, remaining));
            }
            // Another thread changed the state first: recompute from the fresh state.
        }
    }

    @Override
    public int removeIdleKeys() {
        long nowWindow = windowIndex(time.nanoTime());
        int before = windows.size();
        // Two whole windows without traffic: both counters would be zero, so the state is identical to a
        // brand new key and can be dropped without changing any decision. (Same idea as the token bucket.)
        windows.forEach((key, ref) ->
                windows.computeIfPresent(key, (k, r) -> nowWindow - r.get().windowIndex() >= 2 ? null : r));
        return before - windows.size();
    }

    @Override
    public int trackedKeys() {
        return windows.size();
    }

    private long windowIndex(long nanos) {
        // floorDiv, because System.nanoTime() may be negative and plain "/" would round towards zero.
        return Math.floorDiv(nanos, windowNanos);
    }

    /** Moves the state forward to {@code index}: shifts current into previous, or forgets everything if idle. */
    private static WindowState rolledTo(WindowState state, long index) {
        if (index <= state.windowIndex()) {
            return state; // same window (or a slightly older clock reading: treat as the same window)
        }
        if (index == state.windowIndex() + 1) {
            return new WindowState(index, state.currentCount(), 0);
        }
        return new WindowState(index, 0, 0); // idle for at least one whole window
    }

    private double estimate(WindowState state, long elapsedInWindowNanos) {
        double fractionElapsed = Math.min(1.0, Math.max(0.0, elapsedInWindowNanos / (double) windowNanos));
        return state.previousCount() * (1.0 - fractionElapsed) + state.currentCount();
    }

    /**
     * Smallest whole number of seconds after which a request would be allowed again (never less than 1).
     * Two cases: the previous window fades out enough before this window ends, or we must wait for the next
     * window, where the current count becomes the "previous" count and fades out from there.
     */
    private long retryAfterSeconds(WindowState state, long elapsedInWindowNanos) {
        double previous = state.previousCount();
        double current = state.currentCount();

        // Case A: need previous * (1 - f) + current <= limit - 1, solved for f inside this window.
        double room = limit - 1 - current;
        if (previous > 0 && room >= 0) {
            double neededFraction = 1.0 - room / previous;
            if (neededFraction < 1.0) {
                double waitNanos = neededFraction * windowNanos - elapsedInWindowNanos;
                return secondsAtLeastOne(waitNanos);
            }
        }

        // Case B: in the next window previous' = current and the fraction starts at 0.
        double neededFractionNext = current > limit - 1 ? 1.0 - (limit - 1) / current : 0.0;
        double waitNanos = (windowNanos - elapsedInWindowNanos) + neededFractionNext * windowNanos;
        return secondsAtLeastOne(waitNanos);
    }

    private static long secondsAtLeastOne(double nanos) {
        return Math.max(1, (long) Math.ceil(nanos / 1_000_000_000.0));
    }
}
