package com.prabhakar.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.support.ManualTimeSource;

class SlidingWindowRateLimiterTest {

    private static final Duration WINDOW = Duration.ofSeconds(10);

    private ManualTimeSource time;
    private SlidingWindowRateLimiter limiter;

    @BeforeEach
    void setUp() {
        time = new ManualTimeSource();
        limiter = new SlidingWindowRateLimiter(10, WINDOW, time); // 10 requests per 10 seconds
        // The fake clock starts at 1 s; move to t = 10 s, the exact start of a window, so the arithmetic is easy.
        time.advanceSeconds(9);
    }

    private int sendUntilRejected(String key) {
        int allowed = 0;
        while (limiter.tryAcquire(key).allowed()) {
            allowed++;
            assertThat(allowed).isLessThan(1000); // safety net against an endless loop
        }
        return allowed;
    }

    @Test
    void allowsUpToTheLimitThenRejects() {
        assertThat(sendUntilRejected("a")).isEqualTo(10);
    }

    @Test
    void reportsLimitAndRemaining() {
        RateLimitResult first = limiter.tryAcquire("a");

        assertThat(first.allowed()).isTrue();
        assertThat(first.limit()).isEqualTo(10);
        assertThat(first.remaining()).isEqualTo(9);
        assertThat(limiter.tryAcquire("a").remaining()).isEqualTo(8);
    }

    @Test
    void rejectionCarriesRetryAfter() {
        sendUntilRejected("a");

        RateLimitResult rejected = limiter.tryAcquire("a");

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
        assertThat(rejected.retryAfterSeconds()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void keysAreIndependent() {
        sendUntilRejected("a");

        assertThat(limiter.tryAcquire("b").allowed()).isTrue();
    }

    @Test
    void preventsTheBoundaryBurstOfAFixedWindow() {
        // 10 requests at the very end of one window ...
        time.advanceMillis(9_900);
        assertThat(sendUntilRejected("a")).isEqualTo(10);

        // ... and 0.2 s later we are in the NEXT window. A fixed-window counter would allow 10 more right now
        // (20 requests within 0.2 s). The sliding window still counts 99% of the previous window.
        time.advanceMillis(200);
        assertThat(limiter.tryAcquire("a").allowed()).isFalse();
    }

    @Test
    void previousWindowFadesOutGradually() {
        time.advanceMillis(9_900);
        sendUntilRejected("a");   // 10 requests at 19.9 s

        time.advanceMillis(5_100); // 25.0 s = halfway into the next window: previous counts 50% = 5

        assertThat(sendUntilRejected("a")).isEqualTo(5);
    }

    @Test
    void fullyRecoversAfterTwoIdleWindows() {
        sendUntilRejected("a");

        time.advanceSeconds(20);

        assertThat(sendUntilRejected("a")).isEqualTo(10);
    }

    @Test
    void retryAfterWithNothingInThePreviousWindowWaitsForTheNextWindow() {
        sendUntilRejected("a");   // 10 requests at t = 10 s (start of the window)
        time.advanceSeconds(2);   // t = 12 s, rejected

        // next window starts at 20 s (8 s away); there the 10 old requests still weigh 100%, and we may
        // send again once they weigh <= 9, i.e. 10% into that window (+1 s): 8 + 1 = 9 s
        assertThat(limiter.tryAcquire("a").retryAfterSeconds()).isEqualTo(9);
    }

    @Test
    void retryAfterWhenThePreviousWindowIsFadingIsShort() {
        time.advanceMillis(9_900);
        sendUntilRejected("a");
        time.advanceMillis(200);  // t = 20.1 s: previous weighs 99%

        // needs previous*(1-f) <= 9, i.e. f >= 0.1 -> 0.9 s from now, rounded up to 1 s
        assertThat(limiter.tryAcquire("a").retryAfterSeconds()).isEqualTo(1);
    }

    @Test
    void waitingForRetryAfterIsAlwaysEnough() {
        // Several different situations; in each one the advertised wait must really lead to an allowed request.
        long[] pauses = {0, 2_000, 9_900, 15_000, 24_000};
        for (long pause : pauses) {
            ManualTimeSource clock = new ManualTimeSource();
            clock.advanceSeconds(9);
            SlidingWindowRateLimiter l = new SlidingWindowRateLimiter(10, WINDOW, clock);

            clock.advanceMillis(pause);
            while (l.tryAcquire("k").allowed()) {
                // fill the limit
            }
            clock.advanceMillis(1_300);
            RateLimitResult rejected = l.tryAcquire("k");
            if (rejected.allowed()) {
                continue; // the pause already let the window slide enough
            }

            clock.advanceSeconds(rejected.retryAfterSeconds());

            assertThat(l.tryAcquire("k").allowed()).as("after waiting %ds (pause %dms)",
                    rejected.retryAfterSeconds(), pause).isTrue();
        }
    }

    @Test
    void removesOnlyIdleKeys() {
        limiter.tryAcquire("old");
        time.advanceSeconds(30);
        limiter.tryAcquire("fresh");
        assertThat(limiter.trackedKeys()).isEqualTo(2);

        int removed = limiter.removeIdleKeys();

        assertThat(removed).isEqualTo(1);
        assertThat(limiter.trackedKeys()).isEqualTo(1);
    }

    @Test
    void doesNotForgetABusyKeyDuringCleanup() {
        sendUntilRejected("busy");
        time.advanceSeconds(5);

        assertThat(limiter.removeIdleKeys()).isZero();
        assertThat(limiter.tryAcquire("busy").allowed()).isFalse();
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new SlidingWindowRateLimiter(0, WINDOW, time))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SlidingWindowRateLimiter(1, Duration.ofNanos(5), time))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void neverAllowsMoreThanTheLimitWhen100ThreadsHammerOneKey() throws Exception {
        SlidingWindowRateLimiter shared = new SlidingWindowRateLimiter(500, WINDOW, new ManualTimeSource());
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(100)) {
            Future<?>[] futures = new Future<?>[100];
            for (int t = 0; t < futures.length; t++) {
                futures[t] = pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < 1_000; i++) {
                        if (shared.tryAcquire("shared-key").allowed()) {
                            allowed.incrementAndGet();
                        }
                    }
                    return null;
                });
            }
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(allowed.get()).isEqualTo(500); // frozen time: exactly the limit, no lost updates
    }
}
