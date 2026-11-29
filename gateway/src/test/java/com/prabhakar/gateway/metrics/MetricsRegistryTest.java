package com.prabhakar.gateway.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.support.ManualTimeSource;

class MetricsRegistryTest {

    private ManualTimeSource time;
    private MetricsRegistry metrics;

    @BeforeEach
    void setUp() {
        time = new ManualTimeSource();
        metrics = new MetricsRegistry(time);
    }

    private static long ms(long millis) {
        return millis * 1_000_000;
    }

    @Test
    void countsTotalsStatusCodesAnd429s() {
        metrics.recordRequest(200, ms(5));
        metrics.recordRequest(200, ms(5));
        metrics.recordRequest(502, ms(5));
        metrics.recordRequest(429, ms(1));

        MetricsSnapshot snapshot = metrics.snapshot();

        assertThat(snapshot.totalRequests()).isEqualTo(4);
        assertThat(snapshot.statusCodes()).containsEntry("200", 2L).containsEntry("502", 1L).containsEntry("429", 1L);
        assertThat(snapshot.rateLimited()).isEqualTo(1);
    }

    @Test
    void reportsLatencyPercentiles() {
        for (int i = 0; i < 99; i++) {
            metrics.recordRequest(200, ms(10));
        }
        metrics.recordRequest(200, ms(900));

        MetricsSnapshot.Latency latency = metrics.snapshot().latencyMs();

        assertThat(latency.count()).isEqualTo(100);
        assertThat(latency.p50()).isEqualTo(10);
        assertThat(latency.p95()).isEqualTo(10);
        assertThat(latency.p99()).isEqualTo(10);
    }

    @Test
    void requestsPerSecondIsTheAverageOverTheLastTenSeconds() {
        for (int second = 0; second < 5; second++) {
            for (int i = 0; i < 100; i++) {
                metrics.recordRequest(200, ms(1));
            }
            time.advanceSeconds(1);
        }

        // 500 requests spread over the last 10-second window = 50 per second
        assertThat(metrics.snapshot().requestsPerSecond()).isCloseTo(50.0, within(0.01));
    }

    @Test
    void oldTrafficFallsOutOfTheRateWindow() {
        for (int i = 0; i < 100; i++) {
            metrics.recordRequest(200, ms(1));
        }

        time.advanceSeconds(11);

        assertThat(metrics.snapshot().requestsPerSecond()).isZero();
        assertThat(metrics.snapshot().totalRequests()).isEqualTo(100); // the total never forgets
    }

    @Test
    void tracksUptime() {
        time.advanceSeconds(42);

        assertThat(metrics.snapshot().uptimeSeconds()).isEqualTo(42);
    }
}
