package com.prabhakar.gateway.health;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Passive health check: watches REAL traffic instead of sending test pings.
 * If a backend fails {@code threshold} times in a row it is ejected (skipped by the load balancer)
 * for {@code ejectionTime}. Any success resets the streak.
 *
 * Counting stays on the Backend (an AtomicInteger), so this class itself holds no mutable state
 * and is safe to call from any request thread.
 */
public class PassiveHealthPolicy {

    private static final Logger log = LoggerFactory.getLogger(PassiveHealthPolicy.class);

    private final int threshold;
    private final Duration ejectionTime;

    public PassiveHealthPolicy(int threshold, Duration ejectionTime) {
        if (threshold < 1) {
            throw new IllegalArgumentException("threshold must be >= 1");
        }
        this.threshold = threshold;
        this.ejectionTime = ejectionTime;
    }

    public void recordSuccess(Backend backend) {
        backend.consecutiveFailures().set(0);
    }

    public void recordFailure(Backend backend) {
        backend.recordFailure();
        int streak = backend.consecutiveFailures().incrementAndGet();
        // The streak is NOT reset when we eject. After the ejection ends, the very next failure
        // ejects again at once (the backend is on probation); the first success clears the streak.
        if (streak >= threshold) {
            boolean alreadyEjected = backend.isEjected();
            backend.eject(ejectionTime);
            if (!alreadyEjected) {
                log.warn("Ejecting {} for {} after {} consecutive failures", backend.id(), ejectionTime, streak);
            }
        }
    }
}
