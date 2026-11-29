package com.prabhakar.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class RetryPolicyTest {

    // up to 4 tries; wait limit 100 ms, 200 ms, 400 ms ... capped at 500 ms
    private final RetryPolicy policy = new RetryPolicy(4, Duration.ofMillis(100), 2.0, Duration.ofMillis(500));

    @Test
    void onlyIdempotentMethodsAreRetried() {
        for (String method : new String[] {"GET", "HEAD", "PUT", "DELETE", "get"}) {
            assertThat(policy.canRetry(method, 1)).as(method).isTrue();
        }
        for (String method : new String[] {"POST", "PATCH"}) {
            assertThat(policy.canRetry(method, 1)).as(method).isFalse();
        }
    }

    @Test
    void stopsAfterMaxAttempts() {
        assertThat(policy.canRetry("GET", 3)).isTrue();
        assertThat(policy.canRetry("GET", 4)).isFalse(); // 4 tries already made
    }

    @Test
    void backoffLimitDoublesAndIsCapped() {
        assertThat(policy.backoffLimit(1)).isEqualTo(Duration.ofMillis(100));
        assertThat(policy.backoffLimit(2)).isEqualTo(Duration.ofMillis(200));
        assertThat(policy.backoffLimit(3)).isEqualTo(Duration.ofMillis(400));
        assertThat(policy.backoffLimit(4)).isEqualTo(Duration.ofMillis(500)); // would be 800, capped
        assertThat(policy.backoffLimit(10)).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void actualBackoffIsRandomBetweenZeroAndTheLimit() {
        for (int attempt = 1; attempt <= 4; attempt++) {
            for (int i = 0; i < 500; i++) {
                Duration wait = policy.backoff(attempt);
                assertThat(wait).isBetween(Duration.ZERO, policy.backoffLimit(attempt));
            }
        }
    }

    @Test
    void jitterReallyVariesTheWait() {
        long distinct = java.util.stream.IntStream.range(0, 200)
                .mapToObj(i -> policy.backoff(3)).distinct().count();

        assertThat(distinct).isGreaterThan(20);
    }

    @Test
    void randomSourceCanBeReplacedForPredictableTests() {
        RetryPolicy predictable = new RetryPolicy(3, Duration.ofMillis(100), 2.0, Duration.ofSeconds(1),
                bound -> bound - 1); // always the maximum

        assertThat(predictable.backoff(1)).isEqualTo(Duration.ofMillis(100));
        assertThat(predictable.backoff(2)).isEqualTo(Duration.ofMillis(200));
    }

    @Test
    void zeroInitialBackoffMeansNoWaiting() {
        RetryPolicy noWait = new RetryPolicy(3, Duration.ZERO, 2.0, Duration.ofSeconds(1));

        assertThat(noWait.backoff(2)).isEqualTo(Duration.ZERO);
    }

    @Test
    void rejectsInvalidAttemptCount() {
        assertThatThrownBy(() -> new RetryPolicy(0, Duration.ofMillis(1), 2.0, Duration.ofMillis(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
