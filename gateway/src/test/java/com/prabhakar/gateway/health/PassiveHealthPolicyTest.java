package com.prabhakar.gateway.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.support.ManualTimeSource;

class PassiveHealthPolicyTest {

    private ManualTimeSource time;
    private BackendRegistry registry;
    private Backend backend;
    private PassiveHealthPolicy policy;

    @BeforeEach
    void setUp() {
        time = new ManualTimeSource();
        registry = new BackendRegistry(time);
        backend = registry.add("http://localhost:1", 1);
        policy = new PassiveHealthPolicy(3, Duration.ofSeconds(30), registry, 100);
    }

    @Test
    void neverEjectsMoreThanTheConfiguredShareOfTheFleet() {
        Backend second = registry.add("http://localhost:2", 1);
        Backend third = registry.add("http://localhost:3", 1);
        PassiveHealthPolicy capped = new PassiveHealthPolicy(3, Duration.ofSeconds(30), registry, 50);

        for (int i = 0; i < 3; i++) {
            capped.recordFailure(backend);   // 1 of 3 ejected = 33%: allowed
        }
        for (int i = 0; i < 5; i++) {
            capped.recordFailure(second);    // would make 2 of 3 = 66% > 50%: refused
            capped.recordFailure(third);
        }

        assertThat(backend.isEjected()).isTrue();
        assertThat(second.isEjected()).isFalse();
        assertThat(third.isEjected()).isFalse();
    }

    @Test
    void theOnlyBackendIsNeverEjectedWithAFiftyPercentCap() {
        PassiveHealthPolicy capped = new PassiveHealthPolicy(3, Duration.ofSeconds(30), registry, 50);

        for (int i = 0; i < 10; i++) {
            capped.recordFailure(backend);
        }

        assertThat(backend.isAvailable()).isTrue();
    }

    @Test
    void twoFailuresAreNotEnough() {
        policy.recordFailure(backend);
        policy.recordFailure(backend);

        assertThat(backend.isAvailable()).isTrue();
    }

    @Test
    void thirdConsecutiveFailureEjectsTheBackend() {
        policy.recordFailure(backend);
        policy.recordFailure(backend);
        policy.recordFailure(backend);

        assertThat(backend.isEjected()).isTrue();
        assertThat(backend.isAvailable()).isFalse();
        assertThat(registry.eligible(RequestContextFixture.any())).isEmpty();
    }

    @Test
    void aSuccessInTheMiddleResetsTheStreak() {
        policy.recordFailure(backend);
        policy.recordFailure(backend);
        policy.recordSuccess(backend);
        policy.recordFailure(backend);
        policy.recordFailure(backend);

        assertThat(backend.isAvailable()).isTrue();
    }

    @Test
    void backendComesBackAfterTheEjectionTime() {
        for (int i = 0; i < 3; i++) {
            policy.recordFailure(backend);
        }

        time.advanceSeconds(29);
        assertThat(backend.isAvailable()).isFalse();

        time.advanceSeconds(2);
        assertThat(backend.isAvailable()).isTrue();
    }

    @Test
    void firstFailureAfterEjectionEjectsAgainImmediately() {
        for (int i = 0; i < 3; i++) {
            policy.recordFailure(backend);
        }
        time.advanceSeconds(31);
        assertThat(backend.isAvailable()).isTrue();

        policy.recordFailure(backend); // still broken: on probation, so one failure is enough

        assertThat(backend.isAvailable()).isFalse();
    }

    @Test
    void successAfterEjectionClearsTheStreak() {
        for (int i = 0; i < 3; i++) {
            policy.recordFailure(backend);
        }
        time.advanceSeconds(31);

        policy.recordSuccess(backend);
        policy.recordFailure(backend);

        assertThat(backend.isAvailable()).isTrue();
    }

    @Test
    void failuresAreCountedForMetrics() {
        policy.recordFailure(backend);
        policy.recordFailure(backend);

        assertThat(backend.totalFailures()).isEqualTo(2);
    }
}
