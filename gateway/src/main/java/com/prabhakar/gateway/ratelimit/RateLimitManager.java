package com.prabhakar.gateway.ratelimit;

import com.prabhakar.gateway.common.TimeSource;

/**
 * Owns the currently active RateLimiter. The admin API (step 6) can replace it at runtime.
 * Note: switching or changing limits creates a NEW limiter, so existing per-key counters start fresh.
 * That is acceptable for an admin action and much simpler than migrating live state.
 */
public class RateLimitManager {

    /** Limiter and the settings it was built from, swapped together so readers never see a mismatch. */
    private record Active(RateLimiter limiter, RateLimitSettings settings) {
    }

    private final TimeSource time;

    // volatile: one admin thread writes, every request thread reads. One reference swap, no lock.
    private volatile Active active;

    public RateLimitManager(RateLimitSettings initial, TimeSource time) {
        this.time = time;
        reconfigure(initial);
    }

    public RateLimiter current() {
        return active.limiter();
    }

    public RateLimitSettings settings() {
        return active.settings();
    }

    public void reconfigure(RateLimitSettings settings) {
        // Build (and validate) first; only a fully valid limiter is ever published.
        this.active = new Active(create(settings), settings);
    }

    public int removeIdleKeys() {
        return active.limiter().removeIdleKeys();
    }

    private RateLimiter create(RateLimitSettings s) {
        return switch (s.algorithm()) {
            case TOKEN_BUCKET -> new TokenBucketRateLimiter(s.capacity(), s.refillPerSecond(), time);
            case SLIDING_WINDOW -> new SlidingWindowRateLimiter(s.windowLimit(), s.window(), time);
        };
    }
}
