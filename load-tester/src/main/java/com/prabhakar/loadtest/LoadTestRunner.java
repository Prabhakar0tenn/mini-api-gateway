package com.prabhakar.loadtest;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Starts {@code concurrency} virtual threads; each one sends requests back to back (one at a time) until
 * the deadline. Virtual threads make "1000 clients blocked waiting for responses" cheap.
 */
public class LoadTestRunner {

    /**
     * Numbers collected by ONE worker. Only that worker's thread touches it, so plain fields are enough:
     * no atomics, no locks and therefore no contention that could slow the load generator itself.
     * The main thread reads them only after the worker has finished (Future.get gives the needed ordering).
     */
    private static final class WorkerStats {
        long success;
        long rateLimited;
        long otherClientErr;
        long serverErrors;
        long networkErrors;
        long[] latencies = new long[1024];
        int latencyCount;

        void addLatency(long nanos) {
            if (latencyCount == latencies.length) {
                latencies = Arrays.copyOf(latencies, latencies.length * 2);
            }
            latencies[latencyCount++] = nanos;
        }
    }

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public LoadTestResult run(LoadTestConfig config) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(config.target())
                .timeout(Duration.ofSeconds(30))
                .GET();
        if (config.apiKey() != null) {
            builder.header("X-API-Key", config.apiKey());
        }
        HttpRequest request = builder.build(); // immutable, so all workers can share it

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + config.duration().toNanos();

        List<WorkerStats> allStats = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<WorkerStats>> futures = new ArrayList<>();
            for (int i = 0; i < config.concurrency(); i++) {
                futures.add(executor.submit(() -> work(request, deadlineNanos)));
            }
            for (Future<WorkerStats> future : futures) {
                allStats.add(future.get());
            }
        }
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        return merge(allStats, elapsedSeconds);
    }

    private WorkerStats work(HttpRequest request, long deadlineNanos) {
        WorkerStats stats = new WorkerStats();
        // "deadline - now > 0" instead of "now < deadline": the safe way to compare nanoTime values.
        while (deadlineNanos - System.nanoTime() > 0) {
            long start = System.nanoTime();
            try {
                HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                long latency = System.nanoTime() - start;
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    stats.success++;
                    stats.addLatency(latency);
                } else if (status == 429) {
                    stats.rateLimited++;
                } else if (status >= 500) {
                    stats.serverErrors++;
                } else {
                    stats.otherClientErr++;
                }
            } catch (IOException e) {
                stats.networkErrors++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return stats;
            }
        }
        return stats;
    }

    private static LoadTestResult merge(List<WorkerStats> allStats, double elapsedSeconds) {
        long success = 0;
        long rateLimited = 0;
        long otherClientErr = 0;
        long serverErrors = 0;
        long networkErrors = 0;
        int latencyTotal = 0;
        for (WorkerStats s : allStats) {
            success += s.success;
            rateLimited += s.rateLimited;
            otherClientErr += s.otherClientErr;
            serverErrors += s.serverErrors;
            networkErrors += s.networkErrors;
            latencyTotal += s.latencyCount;
        }
        long[] latencies = new long[latencyTotal];
        int offset = 0;
        for (WorkerStats s : allStats) {
            System.arraycopy(s.latencies, 0, latencies, offset, s.latencyCount);
            offset += s.latencyCount;
        }
        Arrays.sort(latencies);
        return new LoadTestResult(elapsedSeconds, success, rateLimited, otherClientErr, serverErrors,
                networkErrors, latencies);
    }
}
