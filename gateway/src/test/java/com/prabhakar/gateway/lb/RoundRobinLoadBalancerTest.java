package com.prabhakar.gateway.lb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.health.HealthState;

class RoundRobinLoadBalancerTest {

    private BackendRegistry registry;
    private RoundRobinLoadBalancer lb;
    private final RequestContext ctx = RequestContext.of("1.2.3.4", null, "GET", "/api/x");

    @BeforeEach
    void setUp() {
        registry = new BackendRegistry();
        lb = new RoundRobinLoadBalancer(registry);
    }

    @Test
    void returnsEmptyWhenNoBackends() {
        assertThat(lb.choose(ctx)).isEmpty();
    }

    @Test
    void cyclesThroughBackendsInOrder() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        Backend c = registry.add("http://localhost:3", 1);

        assertThat(lb.choose(ctx)).contains(a);
        assertThat(lb.choose(ctx)).contains(b);
        assertThat(lb.choose(ctx)).contains(c);
        assertThat(lb.choose(ctx)).contains(a);
    }

    @Test
    void distributesEvenly() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);

        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < 3000; i++) {
            Optional<Backend> chosen = lb.choose(ctx);
            counts.merge(chosen.orElseThrow().id(), 1, Integer::sum);
        }

        assertThat(counts.values()).containsOnly(1000);
    }

    @Test
    void skipsUnhealthyBackends() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        a.setState(HealthState.UNHEALTHY);

        for (int i = 0; i < 5; i++) {
            assertThat(lb.choose(ctx)).contains(b);
        }
    }

    @Test
    void skipsBackendsExcludedByTheRequest() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        RequestContext retry = new RequestContext("1.2.3.4", null, "GET", "/api/x", Set.of(a.id()));

        for (int i = 0; i < 5; i++) {
            assertThat(lb.choose(retry)).contains(b);
        }
    }

    @Test
    void returnsEmptyWhenAllBackendsUnhealthy() {
        registry.add("http://localhost:1", 1).setState(HealthState.UNHEALTHY);
        assertThat(lb.choose(ctx)).isEmpty();
    }

    @Test
    void survivesCounterOverflow() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        // Start just before Integer.MAX_VALUE so the counter wraps to a negative number during the loop.
        RoundRobinLoadBalancer nearOverflow = new RoundRobinLoadBalancer(registry, Integer.MAX_VALUE - 1);

        for (int i = 0; i < 10; i++) {
            assertThat(nearOverflow.choose(ctx)).isPresent();
        }
    }
}
