package com.prabhakar.gateway.metrics;

import java.util.concurrent.atomic.LongAdder;

/**
 * Latency histogram: instead of storing every latency, count how many requests fell into each
 * fixed bucket (<= 1 ms, <= 2 ms, <= 5 ms ...). Percentiles are then read from the bucket counts.
 *
 * Why this and not a ring buffer of the last N latencies?
 *  + Recording is one LongAdder.increment(): lock-free and constant time, so it is safe on every request.
 *  + Memory is fixed (one counter per bucket) no matter how many requests we serve.
 *  + Reading a percentile never sorts anything or blocks writers.
 *  - Precision is limited to the bucket width: a reported p99 of 100 ms means "99% of requests took at most
 *    100 ms" (the bucket's upper bound), not an exact value. A ring buffer would be exact but needs a lock (or
 *    careful atomics) to write and a sort to read, and only remembers the most recent N requests.
 * The load tester (step 7) measures exact latencies on the client side.
 */
public class LatencyHistogram {

    // Upper bounds in milliseconds; a request goes into the first bucket whose bound is >= its latency.
    private static final long[] BOUNDS_MS = {1, 2, 5, 10, 25, 50, 75, 100, 150, 200, 300, 500, 750,
            1000, 2000, 5000, 10000};

    // One extra counter at the end for "slower than the largest bound".
    private final LongAdder[] buckets = new LongAdder[BOUNDS_MS.length + 1];

    public LatencyHistogram() {
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new LongAdder(); // LongAdder: many writer threads, rare readers
        }
    }

    public void record(long latencyNanos) {
        double latencyMs = latencyNanos / 1_000_000.0;
        int index = BOUNDS_MS.length; // overflow bucket by default
        for (int i = 0; i < BOUNDS_MS.length; i++) {
            if (latencyMs <= BOUNDS_MS[i]) {
                index = i;
                break;
            }
        }
        buckets[index].increment();
    }

    /** Percentile (0-100) as the upper bound of the bucket that contains it. 0 when nothing was recorded. */
    public long percentileMs(double percentile) {
        // Read all counters once. Writers keep going meanwhile, so this is a close approximation, which is fine.
        long[] counts = new long[buckets.length];
        long total = 0;
        for (int i = 0; i < buckets.length; i++) {
            counts[i] = buckets[i].sum();
            total += counts[i];
        }
        if (total == 0) {
            return 0;
        }
        long rank = (long) Math.ceil(percentile / 100.0 * total); // the rank-th fastest request
        long seen = 0;
        for (int i = 0; i < counts.length; i++) {
            seen += counts[i];
            if (seen >= rank) {
                // The overflow bucket has no upper bound: report the largest known bound ("at least this slow").
                return BOUNDS_MS[Math.min(i, BOUNDS_MS.length - 1)];
            }
        }
        return BOUNDS_MS[BOUNDS_MS.length - 1];
    }

    public long count() {
        long total = 0;
        for (LongAdder bucket : buckets) {
            total += bucket.sum();
        }
        return total;
    }
}
