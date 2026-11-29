package com.prabhakar.gateway.common;

/**
 * Where "now" comes from. Production code never calls System.nanoTime() directly; it asks a TimeSource.
 * Tests plug in a fake one and move time by hand, so no test needs Thread.sleep() and none is flaky.
 */
public interface TimeSource {

    /** Monotonic clock for measuring durations (never goes backwards, unrelated to wall-clock time). */
    long nanoTime();

    /** Wall-clock time in epoch milliseconds (for timestamps and time windows). */
    long currentTimeMillis();
}
