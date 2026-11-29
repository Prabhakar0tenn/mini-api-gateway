package com.prabhakar.gateway.lb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.health.HealthState;

class WeightedRoundRobinLoadBalancerTest {

    private BackendRegistry registry;
    private WeightedRoundRobinLoadBalancer lb;
    private final RequestContext ctx = RequestContext.of("1.2.3.4", null, "GET", "/api/x");

    @BeforeEach
    void setUp() {
        registry = new BackendRegistry();
        lb = new WeightedRoundRobinLoadBalancer(registry);
    }

    private List<String> pick(int times) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < times; i++) {
            ids.add(lb.choose(ctx).orElseThrow().id());
        }
        return ids;
    }

    @Test
    void returnsEmptyWhenNoBackends() {
        assertThat(lb.choose(ctx)).isEmpty();
    }

    @Test
    void producesTheSmoothNginxSequenceForWeights5_1_1() {
        Backend a = registry.add("http://localhost:1", 5);
        Backend b = registry.add("http://localhost:2", 1);
        Backend c = registry.add("http://localhost:3", 1);

        // Classic result from the nginx algorithm: the heavy backend is spread out, not bunched up.
        assertThat(pick(7)).containsExactly(a.id(), a.id(), b.id(), a.id(), c.id(), a.id(), a.id());
    }

    @Test
    void followsWeightsOverALongRun() {
        Backend a = registry.add("http://localhost:1", 5);
        Backend b = registry.add("http://localhost:2", 3);
        Backend c = registry.add("http://localhost:3", 2);

        Map<String, Integer> counts = new HashMap<>();
        pick(1000).forEach(id -> counts.merge(id, 1, Integer::sum));

        assertThat(counts).containsEntry(a.id(), 500).containsEntry(b.id(), 300).containsEntry(c.id(), 200);
    }

    @Test
    void equalWeightsBehaveLikeRoundRobin() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);

        assertThat(pick(4)).containsExactly(a.id(), b.id(), a.id(), b.id());
    }

    @Test
    void neverPicksAnUnhealthyBackendAndRecoversWhenItReturns() {
        Backend a = registry.add("http://localhost:1", 3);
        Backend b = registry.add("http://localhost:2", 1);
        a.setState(HealthState.UNHEALTHY);

        assertThat(pick(5)).containsOnly(b.id());

        a.setState(HealthState.HEALTHY);
        Map<String, Integer> counts = new HashMap<>();
        pick(400).forEach(id -> counts.merge(id, 1, Integer::sum));
        assertThat(counts).containsEntry(a.id(), 300).containsEntry(b.id(), 100);
    }

    @Test
    void returnsEmptyWhenAllUnhealthy() {
        registry.add("http://localhost:1", 1).setState(HealthState.UNHEALTHY);

        assertThat(lb.choose(ctx)).isEmpty();
    }
}
