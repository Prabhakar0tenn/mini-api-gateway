package com.prabhakar.gateway.lb;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;

/**
 * Sends each request to the backend that currently has the fewest requests in flight.
 * Good when requests take very different amounts of time: a backend stuck on slow requests
 * automatically receives less new work.
 *
 * The in-flight number comes from Backend.activeConnections(), which ProxyService increments before
 * forwarding and decrements in a finally block.
 */
public class LeastConnectionsLoadBalancer implements LoadBalancer {

    private final BackendRegistry registry;

    // Breaks ties (e.g. all backends idle) in rotation, otherwise the first backend would get everything.
    private final AtomicInteger tieBreaker = new AtomicInteger();

    public LeastConnectionsLoadBalancer(BackendRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Optional<Backend> choose(RequestContext ctx) {
        List<Backend> candidates = registry.eligible(ctx);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        // We read each counter once. Other threads change them while we scan, so the answer can be slightly
        // stale. That is acceptable: the counters are not locked on purpose (a lock here would serialize every
        // request). Worst case two simultaneous requests pick the same backend, and the next pick corrects it.
        int min = Integer.MAX_VALUE;
        List<Backend> leastBusy = new ArrayList<>();
        for (Backend backend : candidates) {
            int active = backend.activeConnections().get();
            if (active < min) {
                min = active;
                leastBusy.clear();
                leastBusy.add(backend);
            } else if (active == min) {
                leastBusy.add(backend);
            }
        }

        int index = Math.floorMod(tieBreaker.getAndIncrement(), leastBusy.size());
        return Optional.of(leastBusy.get(index));
    }
}
