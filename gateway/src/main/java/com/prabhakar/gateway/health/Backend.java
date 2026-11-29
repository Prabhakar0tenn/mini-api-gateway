package com.prabhakar.gateway.health;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import com.prabhakar.gateway.common.TimeSource;
import com.prabhakar.gateway.resilience.CircuitBreaker;

/**
 * One upstream server. Shared by many request threads, so every mutable field is
 * an atomic type or volatile. Identity (id, url, weight) is immutable.
 *
 * A backend can be taken out of rotation for three independent reasons:
 *  - ACTIVE health check says UNHEALTHY (state), or
 *  - PASSIVE ejection: real traffic kept failing, so it is excluded until a deadline (ejectedUntilNanos), or
 *  - its circuit breaker is OPEN (or has no free probe slot in HALF_OPEN).
 */
public final class Backend {

    private static final long NOT_EJECTED = Long.MIN_VALUE;

    private final String id;
    private final URI url;
    private final int weight;
    private final TimeSource time;
    private final CircuitBreaker circuitBreaker;

    // AtomicInteger: many threads increment/decrement it concurrently (least-connections needs this).
    private final AtomicInteger activeConnections = new AtomicInteger();
    // Failures in a row for real proxied traffic (reset by any success). Drives passive ejection.
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    // LongAdder: write-heavy counters that are only read occasionally (metrics). Less contention than AtomicLong.
    private final LongAdder totalRequests = new LongAdder();
    private final LongAdder totalFailures = new LongAdder();

    // volatile: written by the health-check thread, read by every request thread. One writer, so no lock needed.
    private volatile HealthState state = HealthState.HEALTHY;
    // volatile: written by whichever request thread trips the threshold, read by every request thread.
    private volatile long ejectedUntilNanos = NOT_EJECTED;

    public Backend(String id, URI url, int weight, TimeSource time, CircuitBreaker circuitBreaker) {
        this.id = id;
        this.url = url;
        this.weight = weight;
        this.time = time;
        this.circuitBreaker = circuitBreaker;
    }

    public CircuitBreaker circuitBreaker() {
        return circuitBreaker;
    }

    public String id() {
        return id;
    }

    public URI url() {
        return url;
    }

    public int weight() {
        return weight;
    }

    public AtomicInteger activeConnections() {
        return activeConnections;
    }

    public AtomicInteger consecutiveFailures() {
        return consecutiveFailures;
    }

    public long totalRequests() {
        return totalRequests.sum();
    }

    public long totalFailures() {
        return totalFailures.sum();
    }

    public void recordRequest() {
        totalRequests.increment();
    }

    public void recordFailure() {
        totalFailures.increment();
    }

    public HealthState state() {
        return state;
    }

    public void setState(HealthState state) {
        this.state = state;
    }

    /** Excludes this backend from load balancing until the given time has passed. */
    public void eject(Duration duration) {
        ejectedUntilNanos = time.nanoTime() + duration.toNanos();
    }

    public void clearEjection() {
        ejectedUntilNanos = NOT_EJECTED;
        consecutiveFailures.set(0);
    }

    public boolean isEjected() {
        long until = ejectedUntilNanos;
        // "now - until < 0" instead of "now < until": stays correct even if nanoTime wraps around.
        return until != NOT_EJECTED && time.nanoTime() - until < 0;
    }

    /** True when the load balancer may send traffic here: healthy, not ejected, circuit not open. */
    public boolean isAvailable() {
        return state == HealthState.HEALTHY && !isEjected() && circuitBreaker.allowsTraffic();
    }

    @Override
    public String toString() {
        return "Backend[" + id + " " + url + " w=" + weight + " " + state + (isEjected() ? " EJECTED" : "") + "]";
    }
}
