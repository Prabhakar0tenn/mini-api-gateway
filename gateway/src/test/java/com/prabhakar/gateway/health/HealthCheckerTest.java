package com.prabhakar.gateway.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.support.ManualTimeSource;

class HealthCheckerTest {

    /** Probe whose answers the test controls: backend id -> healthy? (default: healthy) */
    private final Map<String, Boolean> answers = new ConcurrentHashMap<>();

    private BackendRegistry registry;
    private HealthChecker checker;
    private Backend a;
    private Backend b;

    @BeforeEach
    void setUp() {
        registry = new BackendRegistry(new ManualTimeSource());
        a = registry.add("http://localhost:1", 1);
        b = registry.add("http://localhost:2", 1);
        // K = 3 failures to go down, M = 2 successes to come back
        checker = new HealthChecker(registry, backend -> answers.getOrDefault(backend.id(), true), 3, 2);
    }

    private void rounds(int count) {
        for (int i = 0; i < count; i++) {
            checker.runOnce();
        }
    }

    @Test
    void healthyBackendsStayHealthy() {
        rounds(5);

        assertThat(a.state()).isEqualTo(HealthState.HEALTHY);
        assertThat(b.state()).isEqualTo(HealthState.HEALTHY);
    }

    @Test
    void goesUnhealthyOnlyAfterKConsecutiveFailures() {
        answers.put(a.id(), false);

        rounds(2);
        assertThat(a.state()).isEqualTo(HealthState.HEALTHY);

        rounds(1);
        assertThat(a.state()).isEqualTo(HealthState.UNHEALTHY);
        assertThat(b.state()).isEqualTo(HealthState.HEALTHY); // only the failing one is affected
    }

    @Test
    void oneGoodPingResetsTheFailureStreak() {
        answers.put(a.id(), false);
        rounds(2);
        answers.put(a.id(), true);
        rounds(1);
        answers.put(a.id(), false);
        rounds(2);

        assertThat(a.state()).isEqualTo(HealthState.HEALTHY);
    }

    @Test
    void recoversOnlyAfterMConsecutiveSuccesses() {
        answers.put(a.id(), false);
        rounds(3);
        assertThat(a.state()).isEqualTo(HealthState.UNHEALTHY);

        answers.put(a.id(), true);
        rounds(1);
        assertThat(a.state()).isEqualTo(HealthState.UNHEALTHY);

        rounds(1);
        assertThat(a.state()).isEqualTo(HealthState.HEALTHY);
    }

    @Test
    void aFailureWhileRecoveringRestartsTheSuccessStreak() {
        answers.put(a.id(), false);
        rounds(3);

        answers.put(a.id(), true);
        rounds(1);
        answers.put(a.id(), false);
        rounds(1);
        answers.put(a.id(), true);
        rounds(1);

        assertThat(a.state()).isEqualTo(HealthState.UNHEALTHY); // only 1 success since the last failure
    }

    @Test
    void recoveryAlsoClearsPassiveEjection() {
        answers.put(a.id(), false);
        rounds(3);
        a.eject(Duration.ofMinutes(10));

        answers.put(a.id(), true);
        rounds(2);

        assertThat(a.isEjected()).isFalse();
        assertThat(a.isAvailable()).isTrue();
    }

    @Test
    void unhealthyBackendIsSkippedByTheRegistry() {
        answers.put(a.id(), false);
        rounds(3);

        assertThat(registry.eligible(RequestContextFixture.any())).containsExactly(b);
    }

    @Test
    void aThrowingProbeCountsAsAFailureAndDoesNotBreakTheRound() {
        HealthChecker explosive = new HealthChecker(registry, backend -> {
            if (backend.id().equals(a.id())) {
                throw new IllegalStateException("boom");
            }
            return true;
        }, 1, 1);

        explosive.runOnce();

        assertThat(a.state()).isEqualTo(HealthState.UNHEALTHY);
        assertThat(b.state()).isEqualTo(HealthState.HEALTHY);
    }

    @Test
    void newlyAddedBackendsAreCheckedToo() {
        Backend added = registry.add("http://localhost:3", 1);
        answers.put(added.id(), false);

        rounds(3);

        assertThat(added.state()).isEqualTo(HealthState.UNHEALTHY);
    }
}
