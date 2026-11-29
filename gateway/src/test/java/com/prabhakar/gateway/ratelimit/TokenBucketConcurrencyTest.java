package com.prabhakar.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.common.SystemTimeSource;
import com.prabhakar.gateway.support.ManualTimeSource;

/** 100 threads hammer one bucket at the same time. The limiter must never hand out more than it should. */
class TokenBucketConcurrencyTest {

    private static final int THREADS = 100;
    private static final int ATTEMPTS_PER_THREAD = 1_000;

    @Test
    void withFrozenTimeExactlyCapacityRequestsAreAllowed() throws Exception {
        // Time does not move, so there is no refill: allowed must be EXACTLY the capacity.
        // Lost updates (two threads spending the same token) would make it larger.
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(500, 10, new ManualTimeSource());

        int allowed = hammer(limiter);

        assertThat(allowed).isEqualTo(500);
    }

    @Test
    void withRealTimeAllowedNeverExceedsCapacityPlusRefill() throws Exception {
        long capacity = 200;
        double refillPerSecond = 100;
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(capacity, refillPerSecond, new SystemTimeSource());

        long start = System.nanoTime();
        int allowed = hammer(limiter);
        double elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0;

        // Upper bound: the initial burst plus everything that could have been refilled while the test ran.
        double maxAllowed = capacity + refillPerSecond * elapsedSeconds;
        assertThat((double) allowed).isLessThanOrEqualTo(maxAllowed + 1);
        assertThat(allowed).isGreaterThanOrEqualTo((int) capacity);
    }

    private int hammer(RateLimiter limiter) throws Exception {
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch startSignal = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            Future<?>[] futures = new Future<?>[THREADS];
            for (int t = 0; t < THREADS; t++) {
                futures[t] = pool.submit(() -> {
                    startSignal.await(); // all threads start at the same moment
                    for (int i = 0; i < ATTEMPTS_PER_THREAD; i++) {
                        if (limiter.tryAcquire("shared-key").allowed()) {
                            allowed.incrementAndGet();
                        }
                    }
                    return null;
                });
            }
            startSignal.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        return allowed.get();
    }
}
