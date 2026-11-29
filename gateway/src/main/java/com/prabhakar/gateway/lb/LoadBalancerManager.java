package com.prabhakar.gateway.lb;

import java.util.Map;

/**
 * Holds all algorithms and remembers which one is active.
 * The admin API can switch it at runtime (step 6) without restarting the gateway.
 */
public class LoadBalancerManager {

    private final Map<LoadBalancingAlgorithm, LoadBalancer> strategies;

    // volatile: the admin thread writes it, request threads read it. A single reference swap, so no lock needed.
    private volatile LoadBalancingAlgorithm active;

    public LoadBalancerManager(Map<LoadBalancingAlgorithm, LoadBalancer> strategies,
                               LoadBalancingAlgorithm initial) {
        this.strategies = Map.copyOf(strategies);
        switchTo(initial);
    }

    public LoadBalancer current() {
        return strategies.get(active);
    }

    public LoadBalancingAlgorithm activeAlgorithm() {
        return active;
    }

    public void switchTo(LoadBalancingAlgorithm algorithm) {
        if (!strategies.containsKey(algorithm)) {
            throw new IllegalArgumentException("Unsupported algorithm: " + algorithm);
        }
        this.active = algorithm;
    }
}
