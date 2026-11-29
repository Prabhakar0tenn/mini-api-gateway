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

class LeastConnectionsLoadBalancerTest {

    private BackendRegistry registry;
    private LeastConnectionsLoadBalancer lb;
    private final RequestContext ctx = RequestContext.of("1.2.3.4", null, "GET", "/api/x");

    @BeforeEach
    void setUp() {
        registry = new BackendRegistry();
        lb = new LeastConnectionsLoadBalancer(registry);
    }

    @Test
    void returnsEmptyWhenNoBackends() {
        assertThat(lb.choose(ctx)).isEmpty();
    }

    @Test
    void picksTheBackendWithFewestActiveConnections() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        Backend c = registry.add("http://localhost:3", 1);
        a.activeConnections().set(5);
        b.activeConnections().set(2);
        c.activeConnections().set(9);

        assertThat(lb.choose(ctx)).contains(b);
    }

    @Test
    void followsLoadAsItChanges() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        a.activeConnections().set(1);
        b.activeConnections().set(3);
        assertThat(lb.choose(ctx)).contains(a);

        a.activeConnections().set(10); // a becomes busy, b is now the least loaded
        assertThat(lb.choose(ctx)).contains(b);
    }

    @Test
    void spreadsEvenlyAcrossTiedBackends() {
        registry.add("http://localhost:1", 1);
        registry.add("http://localhost:2", 1);
        registry.add("http://localhost:3", 1);

        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < 300; i++) {
            counts.merge(lb.choose(ctx).orElseThrow().id(), 1, Integer::sum);
        }

        assertThat(counts.values()).containsOnly(100);
    }

    @Test
    void ignoresUnhealthyBackendsEvenIfTheyAreIdle() {
        Backend idleButDown = registry.add("http://localhost:1", 1);
        Backend busy = registry.add("http://localhost:2", 1);
        idleButDown.setState(HealthState.UNHEALTHY);
        busy.activeConnections().set(50);

        assertThat(lb.choose(ctx)).contains(busy);
    }

    @Test
    void respectsExcludedBackends() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        b.activeConnections().set(100);
        RequestContext retry = new RequestContext("1.2.3.4", null, "GET", "/api/x", Set.of(a.id()));

        assertThat(lb.choose(retry)).contains(b);
    }
}
