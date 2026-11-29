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
    private final BackendRegistry registry;
    private final int maxEjectionPercent;

    /**
     * @param maxEjectionPercent never eject so many backends that more than this percentage of the fleet is out.
     *                           Without a cap, a burst of failures (for example a shared database hiccup) could eject
     *                           EVERY backend and turn a partial outage into a total one.
     */
    public PassiveHealthPolicy(int threshold, Duration ejectionTime, BackendRegistry registry,
                               int maxEjectionPercent) {
        if (threshold < 1) {
            throw new IllegalArgumentException("threshold must be >= 1");
        }
        if (maxEjectionPercent < 0 || maxEjectionPercent > 100) {
            throw new IllegalArgumentException("maxEjectionPercent must be 0..100");
        }
        this.threshold = threshold;
        this.ejectionTime = ejectionTime;
        this.registry = registry;
        this.maxEjectionPercent = maxEjectionPercent;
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
            if (!alreadyEjected && !withinEjectionCap()) {
                log.warn("Not ejecting {} ({} failures in a row): too many backends are already ejected",
                        backend.id(), streak);
                return;
            }
            backend.eject(ejectionTime);
            if (!alreadyEjected) {
                log.warn("Ejecting {} for {} after {} consecutive failures", backend.id(), ejectionTime, streak);
            }
        }
    }

    /** Would ejecting one more backend still respect the cap? (Approximate: concurrent ejections may race.) */
    private boolean withinEjectionCap() {
        int total = registry.all().size();
        long ejected = registry.all().stream().filter(Backend::isEjected).count();
        return (ejected + 1) * 100 <= (long) total * maxEjectionPercent;
    }
}
