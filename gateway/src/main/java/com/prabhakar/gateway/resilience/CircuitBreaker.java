package com.prabhakar.gateway.resilience;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.prabhakar.gateway.common.TimeSource;

/**
 * Circuit breaker for ONE backend. Like the fuse in a house: when a backend keeps failing we stop
 * sending it traffic (fail fast) instead of making every user wait for a timeout, and we test it
 * carefully before trusting it again.
 *
 * <pre>
 *   CLOSED  --(failure rate too high)-->  OPEN  --(open duration passed)-->  HALF_OPEN
 *      ^                                    ^                                    |
 *      +----(all probes succeeded)----------|----(any probe failed)--------------+
 * </pre>
 *
 * CLOSED:    normal. The last N results are remembered; if enough of them failed, go OPEN.
 * OPEN:      every call is refused immediately, until the open duration has passed.
 * HALF_OPEN: only a few "probe" calls are let through. All succeed -> CLOSED. Any fails -> OPEN again.
 *
 * Usage: tryAcquirePermission() before the call; exactly one of recordSuccess()/recordFailure() after it.
 */
public class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

    private final String name;
    private final CircuitBreakerSettings settings;
    private final TimeSource time;
    private final long openNanos;

    // All state changes happen inside synchronized (lock). A transition touches several fields together
    // (state, window, probe counters), which atomics cannot update as one step. The critical sections are a
    // few arithmetic operations with no I/O and the lock is per backend, so contention is tiny.
    private final Object lock = new Object();

    // volatile: written under the lock, but also READ without it by allowsTraffic(), which every request calls
    // for every backend while load balancing. A stale read is harmless because tryAcquirePermission() re-checks.
    private volatile State state = State.CLOSED;
    private volatile long openedAtNanos;
    private volatile int probesIssued;

    // Guarded by lock. Ring buffer with the outcome of the last N calls (true = failure).
    private final boolean[] window;
    private int windowIndex;
    private int windowCount;
    private int windowFailures;
    private int probeSuccesses;

    public CircuitBreaker(String name, CircuitBreakerSettings settings, TimeSource time) {
        this.name = name;
        this.settings = settings;
        this.time = time;
        this.openNanos = settings.openDuration().toNanos();
        this.window = new boolean[settings.windowSize()];
    }

    public State state() {
        return state;
    }

    /**
     * Cheap, lock-free "would a call be allowed right now?" used by the load balancer to skip broken
     * backends. It does NOT reserve a probe slot; tryAcquirePermission() does.
     */
    public boolean allowsTraffic() {
        return switch (state) {
            case CLOSED -> true;
            case OPEN -> cooldownOver();
            case HALF_OPEN -> probesIssued < settings.halfOpenProbes();
        };
    }

    /** Asks permission for one call. A false answer means: do not call this backend. */
    public boolean tryAcquirePermission() {
        synchronized (lock) {
            if (state == State.OPEN) {
                if (!cooldownOver()) {
                    return false;
                }
                // Lazy transition: no timer thread; the first caller after the cooldown starts the probing.
                enterHalfOpen();
            }
            if (state == State.HALF_OPEN) {
                if (probesIssued >= settings.halfOpenProbes()) {
                    return false; // enough probes already in flight, everyone else waits for their verdict
                }
                probesIssued++;
            }
            return true;
        }
    }

    public void recordSuccess() {
        synchronized (lock) {
            switch (state) {
                case CLOSED -> addToWindow(false);
                case HALF_OPEN -> {
                    probeSuccesses++;
                    if (probeSuccesses >= settings.halfOpenProbes()) {
                        enterClosed();
                    }
                }
                case OPEN -> {
                    // A late result from a call started before the circuit opened. Ignore it.
                }
            }
        }
    }

    public void recordFailure() {
        synchronized (lock) {
            switch (state) {
                case CLOSED -> {
                    addToWindow(true);
                    if (windowCount >= settings.minimumCalls()
                            && windowFailures * 100 >= settings.failureRatePercent() * windowCount) {
                        enterOpen("failure rate " + (windowFailures * 100 / windowCount) + "% in last " + windowCount);
                    }
                }
                case HALF_OPEN -> enterOpen("probe failed");
                case OPEN -> {
                    // Late result from before opening. Ignore it.
                }
            }
        }
    }

    private boolean cooldownOver() {
        // "now - openedAt >= duration" instead of comparing absolute values: safe even if nanoTime wraps.
        return time.nanoTime() - openedAtNanos >= openNanos;
    }

    private void addToWindow(boolean failure) {
        if (windowCount == window.length) {
            if (window[windowIndex]) {
                windowFailures--; // the oldest result falls out of the window
            }
        } else {
            windowCount++;
        }
        window[windowIndex] = failure;
        if (failure) {
            windowFailures++;
        }
        windowIndex = (windowIndex + 1) % window.length;
    }

    private void resetWindow() {
        java.util.Arrays.fill(window, false);
        windowIndex = 0;
        windowCount = 0;
        windowFailures = 0;
    }

    private void enterOpen(String reason) {
        openedAtNanos = time.nanoTime();
        state = State.OPEN;
        log.warn("Circuit {} OPEN ({})", name, reason);
    }

    private void enterHalfOpen() {
        probeSuccesses = 0;
        probesIssued = 0;
        state = State.HALF_OPEN;
        log.info("Circuit {} HALF_OPEN (probing)", name);
    }

    private void enterClosed() {
        resetWindow(); // start with a clean slate: old failures must not count against a recovered backend
        state = State.CLOSED;
        log.info("Circuit {} CLOSED (recovered)", name);
    }
}
