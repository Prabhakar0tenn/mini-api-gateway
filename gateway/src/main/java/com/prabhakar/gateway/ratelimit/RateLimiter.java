package com.prabhakar.gateway.ratelimit;

/** Strategy interface: one implementation per rate-limiting algorithm. */
public interface RateLimiter {

    /** Tries to take one permit for this key (an API key or client IP). Never blocks. */
    RateLimitResult tryAcquire(String key);

    /** Deletes state of keys that have been idle, so memory does not grow forever. Returns how many were removed. */
    int removeIdleKeys();

    /** Number of keys currently tracked (for tests and metrics). */
    int trackedKeys();
}
