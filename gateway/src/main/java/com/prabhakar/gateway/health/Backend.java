package com.prabhakar.gateway.health;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * One upstream server. Shared by many request threads, so every mutable field is
 * an atomic type or volatile. Identity (id, url, weight) is immutable.
 */
public final class Backend {

    private final String id;
    private final URI url;
    private final int weight;

    // AtomicInteger: many threads increment/decrement it concurrently (least-connections needs this).
    private final AtomicInteger activeConnections = new AtomicInteger();
    // LongAdder: write-heavy counter that is only read occasionally (metrics). Less contention than AtomicLong.
    private final LongAdder totalRequests = new LongAdder();

    // volatile: written by the health-check thread, read by every request thread. One writer, so no lock needed.
    private volatile HealthState state = HealthState.HEALTHY;

    public Backend(String id, URI url, int weight) {
        this.id = id;
        this.url = url;
        this.weight = weight;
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

    public long totalRequests() {
        return totalRequests.sum();
    }

    public void recordRequest() {
        totalRequests.increment();
    }

    public HealthState state() {
        return state;
    }

    public void setState(HealthState state) {
        this.state = state;
    }

    /** True when the load balancer may send traffic here. Later steps also check the circuit breaker. */
    public boolean isAvailable() {
        return state == HealthState.HEALTHY;
    }

    @Override
    public String toString() {
        return "Backend[" + id + " " + url + " w=" + weight + " " + state + "]";
    }
}
