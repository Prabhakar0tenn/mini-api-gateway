package com.prabhakar.gateway.lb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.health.HealthState;

class ConsistentHashLoadBalancerTest {

    private static final int KEYS = 10_000;

    private BackendRegistry registry;
    private ConsistentHashLoadBalancer lb;

    @BeforeEach
    void setUp() {
        registry = new BackendRegistry();
        lb = new ConsistentHashLoadBalancer(registry, 100);
    }

    private RequestContext ctxForKey(String apiKey) {
        return RequestContext.of("9.9.9.9", apiKey, "GET", "/api/x");
    }

    /** Which backend id does each of the test keys map to right now? */
    private Map<String, String> assignments() {
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < KEYS; i++) {
            String key = "user-" + i;
            result.put(key, lb.choose(ctxForKey(key)).orElseThrow().id());
        }
        return result;
    }

    @Test
    void returnsEmptyWhenNoBackends() {
        assertThat(lb.choose(ctxForKey("k"))).isEmpty();
    }

    @Test
    void sameKeyAlwaysGoesToTheSameBackend() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);
        RequestContext ctx = ctxForKey("alice");

        Backend first = lb.choose(ctx).orElseThrow();
        for (int i = 0; i < 100; i++) {
            assertThat(lb.choose(ctx)).contains(first);
        }
    }

    @Test
    void usesClientIpWhenThereIsNoApiKey() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);
        RequestContext sameIpA = RequestContext.of("10.0.0.7", null, "GET", "/a");
        RequestContext sameIpB = RequestContext.of("10.0.0.7", null, "POST", "/b");

        assertThat(lb.choose(sameIpA)).isEqualTo(lb.choose(sameIpB));
    }

    @Test
    void spreadsKeysRoughlyEvenlyThanksToVirtualNodes() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);

        Map<String, Integer> counts = new HashMap<>();
        assignments().values().forEach(id -> counts.merge(id, 1, Integer::sum));

        assertThat(counts).hasSize(3);
        // Perfect would be 3333 each. Allow a generous margin so the test is not brittle.
        assertThat(counts.values()).allSatisfy(count -> assertThat(count).isBetween(2300, 4400));
    }

    @Test
    void addingABackendOnlyMovesKeysToTheNewBackend() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);
        Map<String, String> before = assignments();

        Backend added = registry.add("http://localhost:4", 1);
        Map<String, String> after = assignments();

        int moved = 0;
        for (String key : before.keySet()) {
            if (!before.get(key).equals(after.get(key))) {
                moved++;
                // The consistent hashing promise: a key may only move TO the new node, never between old ones.
                assertThat(after.get(key)).isEqualTo(added.id());
            }
        }
        // Ideal movement is 1/4 = 25%. Plain "hash % N" would move about 75% of keys.
        double movedShare = moved / (double) KEYS;
        System.out.printf("Consistent hashing: %.1f%% of %d keys moved when a 4th backend was added (ideal 25%%)%n",
                movedShare * 100, KEYS);
        assertThat(movedShare).isBetween(0.10, 0.40);
    }

    @Test
    void removingABackendOnlyMovesItsOwnKeys() {
        registry.add("http://localhost:1", 1);
        Backend removed = registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);
        Map<String, String> before = assignments();

        registry.remove(removed.id());
        Map<String, String> after = assignments();

        for (String key : before.keySet()) {
            if (!before.get(key).equals(removed.id())) {
                assertThat(after.get(key)).isEqualTo(before.get(key));
            }
        }
    }

    @Test
    void unhealthyBackendKeysMoveAwayAndComeBackOnRecovery() {
        registry.add("http://localhost:1", 1);
        Backend sick = registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);
        Map<String, String> healthy = assignments();

        sick.setState(HealthState.UNHEALTHY);
        Map<String, String> degraded = assignments();

        for (String key : healthy.keySet()) {
            assertThat(degraded.get(key)).isNotEqualTo(sick.id());
            if (!healthy.get(key).equals(sick.id())) {
                assertThat(degraded.get(key)).isEqualTo(healthy.get(key));
            }
        }

        sick.setState(HealthState.HEALTHY);
        assertThat(assignments()).isEqualTo(healthy);
    }

    @Test
    void returnsEmptyWhenEveryBackendIsUnhealthy() {
        registry.add("http://localhost:1", 1).setState(HealthState.UNHEALTHY);
        registry.add("http://localhost:2", 1).setState(HealthState.UNHEALTHY);

        assertThat(lb.choose(ctxForKey("k"))).isEmpty();
    }

    @Test
    void retryCanBeSentToADifferentBackend() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        RequestContext original = ctxForKey("alice");
        Backend first = lb.choose(original).orElseThrow();

        RequestContext retry = new RequestContext("9.9.9.9", "alice", "GET", "/api/x", Set.of(first.id()));

        Backend second = lb.choose(retry).orElseThrow();
        assertThat(second).isNotEqualTo(first);
        assertThat(Set.of(a, b)).contains(second);
    }
}
