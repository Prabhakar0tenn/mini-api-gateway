package com.prabhakar.gateway.metrics;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import com.prabhakar.gateway.common.TimeSource;

/**
 * Gateway-wide traffic numbers. Written by every request thread, read by the admin API now and then,
 * so everything is lock-free: LongAdder counters and a ConcurrentHashMap of counters.
 * (Per-backend numbers live on each Backend object.)
 */
public class MetricsRegistry {

    private static final int RATE_WINDOW_SECONDS = 10;

    private final TimeSource time;
    private final long startedAtMillis;

    private final LongAdder totalRequests = new LongAdder();
    // status code -> counter. computeIfAbsent is atomic, so two threads never create two counters for one code.
    private final ConcurrentHashMap<Integer, LongAdder> statusCounts = new ConcurrentHashMap<>();
    private final LatencyHistogram latency = new LatencyHistogram();
    private final RecentRate recentRate = new RecentRate(RATE_WINDOW_SECONDS);

    public MetricsRegistry(TimeSource time) {
        this.time = time;
        this.startedAtMillis = time.currentTimeMillis();
    }

    /** Called once per finished /api request. */
    public void recordRequest(int status, long latencyNanos) {
        totalRequests.increment();
        statusCounts.computeIfAbsent(status, s -> new LongAdder()).increment();
        latency.record(latencyNanos);
        recentRate.record(time.currentTimeMillis() / 1000);
    }

    public MetricsSnapshot snapshot() {
        // TreeMap = sorted by status code, so the JSON is stable and easy to read.
        Map<String, Long> codes = new TreeMap<>();
        statusCounts.forEach((code, counter) -> codes.put(String.valueOf(code), counter.sum()));

        long nowMillis = time.currentTimeMillis();
        return new MetricsSnapshot(
                (nowMillis - startedAtMillis) / 1000,
                totalRequests.sum(),
                recentRate.perSecond(nowMillis / 1000),
                codes,
                codes.getOrDefault("429", 0L),
                new MetricsSnapshot.Latency(latency.count(), latency.percentileMs(50), latency.percentileMs(95),
                        latency.percentileMs(99)));
    }
}
