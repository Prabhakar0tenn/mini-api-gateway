package com.prabhakar.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.support.ManualTimeSource;

class TokenBucketRateLimiterTest {

    private ManualTimeSource time;
    private TokenBucketRateLimiter limiter;

    @BeforeEach
    void setUp() {
        time = new ManualTimeSource();
        limiter = new TokenBucketRateLimiter(5, 1.0, time); // burst of 5, then 1 per second
    }

    @Test
    void allowsBurstUpToCapacityThenRejects() {
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("a").allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire("a").allowed()).isFalse();
    }

    @Test
    void reportsRemainingTokens() {
        assertThat(limiter.tryAcquire("a").remaining()).isEqualTo(4);
        assertThat(limiter.tryAcquire("a").remaining()).isEqualTo(3);
    }

    @Test
    void rejectionCarriesLimitAndRetryAfter() {
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("a");
        }

        RateLimitResult rejected = limiter.tryAcquire("a");

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.limit()).isEqualTo(5);
        assertThat(rejected.remaining()).isZero();
        assertThat(rejected.retryAfterSeconds()).isEqualTo(1); // 1 token per second
    }

    @Test
    void refillsOverTime() {
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("a");
        }
        assertThat(limiter.tryAcquire("a").allowed()).isFalse();

        time.advanceSeconds(2);

        assertThat(limiter.tryAcquire("a").allowed()).isTrue();
        assertThat(limiter.tryAcquire("a").allowed()).isTrue();
        assertThat(limiter.tryAcquire("a").allowed()).isFalse();
    }

    @Test
    void partialRefillIsNotEnough() {
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("a");
        }

        time.advanceMillis(900); // 0.9 token

        assertThat(limiter.tryAcquire("a").allowed()).isFalse();

        time.advanceMillis(100); // now 1.0 token (partial refill was remembered, not lost)

        assertThat(limiter.tryAcquire("a").allowed()).isTrue();
    }

    @Test
    void neverRefillsAboveCapacity() {
        limiter.tryAcquire("a");

        time.advanceSeconds(1000);

        int allowed = 0;
        for (int i = 0; i < 20; i++) {
            if (limiter.tryAcquire("a").allowed()) {
                allowed++;
            }
        }
        assertThat(allowed).isEqualTo(5);
    }

    @Test
    void keysAreIndependent() {
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("a");
        }

        assertThat(limiter.tryAcquire("a").allowed()).isFalse();
        assertThat(limiter.tryAcquire("b").allowed()).isTrue();
    }

    @Test
    void removesOnlyIdleKeys() {
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("busy"); // empty bucket
        }
        limiter.tryAcquire("quiet");    // 4/5 tokens
        assertThat(limiter.trackedKeys()).isEqualTo(2);

        time.advanceSeconds(1);         // quiet is full again, busy only has 1 token
        int removed = limiter.removeIdleKeys();

        assertThat(removed).isEqualTo(1);
        assertThat(limiter.trackedKeys()).isEqualTo(1);
        assertThat(limiter.tryAcquire("busy").allowed()).isTrue();
        assertThat(limiter.tryAcquire("busy").allowed()).isFalse(); // state of busy key was kept
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new TokenBucketRateLimiter(0, 1, time)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenBucketRateLimiter(1, 0, time)).isInstanceOf(IllegalArgumentException.class);
    }
}
