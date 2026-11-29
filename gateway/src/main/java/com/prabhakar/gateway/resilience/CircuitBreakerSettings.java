package com.prabhakar.gateway.resilience;

import java.time.Duration;

/**
 * Tuning knobs of one circuit breaker.
 *
 * @param windowSize           how many of the most recent calls are remembered (CLOSED state)
 * @param minimumCalls         do not judge the failure rate before at least this many calls are in the window
 * @param failureRatePercent   open the circuit when this percentage of the window failed (e.g. 50)
 * @param openDuration         how long the circuit stays OPEN before probes are allowed
 * @param halfOpenProbes       how many probe calls HALF_OPEN lets through; all must succeed to close
 */
public record CircuitBreakerSettings(int windowSize, int minimumCalls, int failureRatePercent,
                                     Duration openDuration, int halfOpenProbes) {

    public CircuitBreakerSettings {
        if (windowSize < 1 || minimumCalls < 1 || minimumCalls > windowSize) {
            throw new IllegalArgumentException("need 1 <= minimumCalls <= windowSize");
        }
        if (failureRatePercent < 1 || failureRatePercent > 100) {
            throw new IllegalArgumentException("failureRatePercent must be 1..100");
        }
        if (halfOpenProbes < 1) {
            throw new IllegalArgumentException("halfOpenProbes must be >= 1");
        }
    }

    public static CircuitBreakerSettings defaults() {
        return new CircuitBreakerSettings(10, 5, 50, Duration.ofSeconds(10), 3);
    }
}
