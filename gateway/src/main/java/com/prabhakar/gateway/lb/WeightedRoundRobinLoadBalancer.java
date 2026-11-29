package com.prabhakar.gateway.lb;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;

/**
 * Smooth weighted round robin (the algorithm nginx uses).
 *
 * Plain weighted round robin sends a burst to the heavy backend: A A A A A B C.
 * The smooth version spreads the same share evenly: A A B A C A A.
 *
 * Every backend keeps a "current weight". On each pick:
 *   1. add each backend's configured weight to its current weight
 *   2. choose the backend with the highest current weight
 *   3. subtract the total weight from the chosen backend's current weight
 */
public class WeightedRoundRobinLoadBalancer implements LoadBalancer {

    private final BackendRegistry registry;

    // backend id -> current weight. Guarded by "lock".
    private final Map<String, Integer> currentWeights = new HashMap<>();
    private final Object lock = new Object();

    public WeightedRoundRobinLoadBalancer(BackendRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Optional<Backend> choose(RequestContext ctx) {
        List<Backend> candidates = registry.eligible(ctx);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        // synchronized is justified here: one pick must update the current weight of EVERY backend as a
        // single step, which cannot be done with separate atomics. The critical section is a short loop over
        // a handful of backends with no I/O inside, so contention is negligible compared with the proxied call.
        synchronized (lock) {
            // Forget backends that were removed or are currently not eligible, so their stale weight
            // does not distort the schedule when they come back.
            currentWeights.keySet().removeIf(id -> candidates.stream().noneMatch(b -> b.id().equals(id)));

            int totalWeight = 0;
            Backend best = null;
            int bestWeight = Integer.MIN_VALUE;

            for (Backend backend : candidates) {
                int updated = currentWeights.getOrDefault(backend.id(), 0) + backend.weight();
                currentWeights.put(backend.id(), updated);
                totalWeight += backend.weight();
                if (updated > bestWeight) {
                    bestWeight = updated;
                    best = backend;
                }
            }

            currentWeights.put(best.id(), bestWeight - totalWeight);
            return Optional.of(best);
        }
    }
}
