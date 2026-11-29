package com.prabhakar.gateway.lb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.health.BackendRegistry;

class LoadBalancerManagerTest {

    private final BackendRegistry registry = new BackendRegistry();
    private final RoundRobinLoadBalancer roundRobin = new RoundRobinLoadBalancer(registry);
    private final LeastConnectionsLoadBalancer leastConnections = new LeastConnectionsLoadBalancer(registry);

    private LoadBalancerManager manager() {
        Map<LoadBalancingAlgorithm, LoadBalancer> strategies = new EnumMap<>(LoadBalancingAlgorithm.class);
        strategies.put(LoadBalancingAlgorithm.ROUND_ROBIN, roundRobin);
        strategies.put(LoadBalancingAlgorithm.LEAST_CONNECTIONS, leastConnections);
        return new LoadBalancerManager(strategies, LoadBalancingAlgorithm.ROUND_ROBIN);
    }

    @Test
    void startsWithTheInitialAlgorithmAndCanSwitchAtRuntime() {
        LoadBalancerManager manager = manager();
        assertThat(manager.current()).isSameAs(roundRobin);

        manager.switchTo(LoadBalancingAlgorithm.LEAST_CONNECTIONS);

        assertThat(manager.current()).isSameAs(leastConnections);
        assertThat(manager.activeAlgorithm()).isEqualTo(LoadBalancingAlgorithm.LEAST_CONNECTIONS);
    }

    @Test
    void refusesAnAlgorithmThatIsNotRegistered() {
        LoadBalancerManager manager = manager();

        assertThatThrownBy(() -> manager.switchTo(LoadBalancingAlgorithm.CONSISTENT_HASH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(manager.activeAlgorithm()).isEqualTo(LoadBalancingAlgorithm.ROUND_ROBIN);
    }
}
