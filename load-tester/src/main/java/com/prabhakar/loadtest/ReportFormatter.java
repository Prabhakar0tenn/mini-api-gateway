package com.prabhakar.loadtest;

import java.util.Locale;

/** Turns a result into the table printed at the end of a run. */
final class ReportFormatter {

    private static final String LINE = "-".repeat(46);

    private ReportFormatter() {
    }

    static String format(LoadTestConfig config, LoadTestResult r) {
        long[] latencies = r.successLatenciesNanosSorted();
        StringBuilder out = new StringBuilder();
        out.append(LINE).append('\n');
        row(out, "Target", config.target().toString());
        row(out, "Concurrency", String.valueOf(config.concurrency()));
        row(out, "Duration (measured)", String.format(Locale.ROOT, "%.2f s", r.elapsedSeconds()));
        out.append(LINE).append('\n');
        row(out, "Total requests", String.valueOf(r.total()));
        row(out, "Requests/sec", String.format(Locale.ROOT, "%.1f", r.requestsPerSecond()));
        row(out, "Successful (2xx)", String.valueOf(r.success()));
        row(out, "Rate limited (429)", String.valueOf(r.rateLimited()));
        row(out, "Other 4xx", String.valueOf(r.otherClientErr()));
        row(out, "Errors (5xx + no response)", String.valueOf(r.errors()));
        out.append(LINE).append('\n');
        row(out, "Latency p50 (2xx only)", millis(Percentiles.nearestRank(latencies, 50)));
        row(out, "Latency p95 (2xx only)", millis(Percentiles.nearestRank(latencies, 95)));
        row(out, "Latency p99 (2xx only)", millis(Percentiles.nearestRank(latencies, 99)));
        row(out, "Latency max (2xx only)", millis(latencies.length == 0 ? 0 : latencies[latencies.length - 1]));
        out.append(LINE).append('\n');
        return out.toString();
    }

    private static void row(StringBuilder out, String label, String value) {
        out.append(String.format(Locale.ROOT, "%-28s %s%n", label, value));
    }

    private static String millis(long nanos) {
        return String.format(Locale.ROOT, "%.2f ms", nanos / 1_000_000.0);
    }
}
