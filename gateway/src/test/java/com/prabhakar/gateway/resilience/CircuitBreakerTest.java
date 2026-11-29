package com.prabhakar.gateway.resilience;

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

import com.prabhakar.gateway.resilience.CircuitBreaker.State;
import com.prabhakar.gateway.support.ManualTimeSource;

class CircuitBreakerTest {

    // window of 10, judged from 5 calls, opens at >= 50% failures, open for 10 s, 3 probes in HALF_OPEN
    private final CircuitBreakerSettings settings = new CircuitBreakerSettings(10, 5, 50, Duration.ofSeconds(10), 3);

    private ManualTimeSource time;
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        time = new ManualTimeSource();
        breaker = new CircuitBreaker("test", settings, time);
    }

    private void fail(int times) {
        for (int i = 0; i < times; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.recordFailure();
        }
    }

    private void succeed(int times) {
        for (int i = 0; i < times; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.recordSuccess();
        }
    }

    private void openTheCircuit() {
        fail(5);
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void startsClosedAndAllowsCalls() {
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.allowsTraffic()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
    }

    @Test
    void doesNotJudgeBeforeMinimumCalls() {
        fail(4); // 100% failures but only 4 calls: not enough evidence yet

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void opensWhenFailureRateReachesThresholdAfterMinimumCalls() {
        fail(5);

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.allowsTraffic()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isFalse();
    }

    @Test
    void staysClosedWhileFailureRateIsBelowThreshold() {
        succeed(6);
        fail(4); // 4 of 10 = 40% < 50%

        assertThat(breaker.state()).isEqualTo(State.CLOSED);

        fail(1); // window slides: oldest success drops out, now 5 failures of 10 = 50%
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void oldFailuresSlideOutOfTheWindow() {
        fail(2);       // 2 failures, still closed (below minimum calls)
        succeed(10);   // window now holds only the last 10 results: all successes
        fail(4);       // 4 of 10 = 40%

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void staysOpenUntilTheOpenDurationHasPassed() {
        openTheCircuit();

        time.advanceSeconds(9);
        assertThat(breaker.allowsTraffic()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isFalse();

        time.advanceSeconds(1);
        assertThat(breaker.allowsTraffic()).isTrue();
    }

    @Test
    void firstCallAfterCooldownMovesToHalfOpen() {
        openTheCircuit();
        time.advanceSeconds(10);

        assertThat(breaker.tryAcquirePermission()).isTrue();

        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
    }

    @Test
    void halfOpenOnlyLetsTheConfiguredNumberOfProbesThrough() {
        openTheCircuit();
        time.advanceSeconds(10);

        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse(); // 4th probe refused
        assertThat(breaker.allowsTraffic()).isFalse();
    }

    @Test
    void closesAfterAllProbesSucceed() {
        openTheCircuit();
        time.advanceSeconds(10);

        succeed(3);

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.allowsTraffic()).isTrue();
    }

    @Test
    void closingForgetsOldFailures() {
        openTheCircuit();
        time.advanceSeconds(10);
        succeed(3);

        fail(4); // would be 9 failures in the old window; a fresh window has 4 calls < minimum

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void aFailedProbeReopensTheCircuitAndRestartsTheCooldown() {
        openTheCircuit();
        time.advanceSeconds(10);
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.recordFailure();

        assertThat(breaker.state()).isEqualTo(State.OPEN);

        time.advanceSeconds(9);
        assertThat(breaker.allowsTraffic()).isFalse(); // cooldown started again from the failed probe
        time.advanceSeconds(1);
        assertThat(breaker.allowsTraffic()).isTrue();
    }

    @Test
    void lateResultsAreIgnoredWhileOpen() {
        openTheCircuit();

        breaker.recordSuccess(); // a slow call that started before the circuit opened
        breaker.recordFailure();

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.allowsTraffic()).isFalse();
    }

    @Test
    void concurrentCallersNeverGetMoreProbesThanAllowed() throws Exception {
        openTheCircuit();
        time.advanceSeconds(10);
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(100)) {
            Future<?>[] futures = new Future<?>[100];
            for (int i = 0; i < futures.length; i++) {
                futures[i] = pool.submit(() -> {
                    go.await();
                    if (breaker.tryAcquirePermission()) {
                        granted.incrementAndGet();
                    }
                    return null;
                });
            }
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(granted.get()).isEqualTo(3);
    }

    @Test
    void rejectsInvalidSettings() {
        assertThatThrownBy(() -> new CircuitBreakerSettings(5, 6, 50, Duration.ofSeconds(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CircuitBreakerSettings(5, 5, 0, Duration.ofSeconds(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CircuitBreakerSettings(5, 5, 50, Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
