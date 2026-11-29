package com.prabhakar.gateway.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

class LatencyHistogramTest {

    private static long ms(double millis) {
        return (long) (millis * 1_000_000);
    }

    @Test
    void emptyHistogramReportsZero() {
        LatencyHistogram h = new LatencyHistogram();

        assertThat(h.count()).isZero();
        assertThat(h.percentileMs(99)).isZero();
    }

    @Test
    void percentilesAreBucketUpperBounds() {
        LatencyHistogram h = new LatencyHistogram();
        for (int i = 0; i < 90; i++) {
            h.record(ms(3));    // bucket <= 5 ms
        }
        for (int i = 0; i < 9; i++) {
            h.record(ms(40));   // bucket <= 50 ms
        }
        h.record(ms(400));      // bucket <= 500 ms

        assertThat(h.count()).isEqualTo(100);
        assertThat(h.percentileMs(50)).isEqualTo(5);
        assertThat(h.percentileMs(90)).isEqualTo(5);
        assertThat(h.percentileMs(95)).isEqualTo(50);
        assertThat(h.percentileMs(99)).isEqualTo(50);
        assertThat(h.percentileMs(100)).isEqualTo(500);
    }

    @Test
    void valueExactlyOnABoundGoesIntoThatBucket() {
        LatencyHistogram h = new LatencyHistogram();
        h.record(ms(10));

        assertThat(h.percentileMs(50)).isEqualTo(10);
    }

    @Test
    void verySlowRequestsLandInTheOverflowBucketAndReportTheLargestBound() {
        LatencyHistogram h = new LatencyHistogram();
        h.record(ms(60_000));

        assertThat(h.count()).isEqualTo(1);
        assertThat(h.percentileMs(99)).isEqualTo(10_000);
    }

    @Test
    void submillisecondRequestsGoIntoTheFirstBucket() {
        LatencyHistogram h = new LatencyHistogram();
        h.record(ms(0.2));

        assertThat(h.percentileMs(50)).isEqualTo(1);
    }

    @Test
    void concurrentRecordingLosesNothing() throws Exception {
        LatencyHistogram h = new LatencyHistogram();
        CountDownLatch go = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(100)) {
            Future<?>[] futures = new Future<?>[100];
            for (int t = 0; t < futures.length; t++) {
                futures[t] = pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < 1000; i++) {
                        h.record(ms(7));
                    }
                    return null;
                });
            }
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(h.count()).isEqualTo(100_000);
    }
}
