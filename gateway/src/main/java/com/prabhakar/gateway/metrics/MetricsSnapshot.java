package com.prabhakar.gateway.metrics;

import java.util.Map;

/**
 * A read-only picture of the gateway's traffic at one moment, ready to be turned into JSON.
 *
 * @param requestsPerSecond average over the last 10 seconds
 * @param statusCodes       how many responses per HTTP status code, e.g. {"200": 950, "429": 40}
 * @param rateLimited       number of 429 responses (also visible in statusCodes)
 */
public record MetricsSnapshot(long uptimeSeconds, long totalRequests, double requestsPerSecond,
                              Map<String, Long> statusCodes, long rateLimited, Latency latencyMs) {

    /** Latency percentiles in milliseconds (upper bound of the histogram bucket, see LatencyHistogram). */
    public record Latency(long count, long p50, long p95, long p99) {
    }
}
