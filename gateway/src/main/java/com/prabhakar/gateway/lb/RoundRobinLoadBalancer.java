package com.prabhakar.gateway.lb;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;

/** Sends request 1 to backend A, request 2 to B, request 3 to C, request 4 to A again, and so on. */
public class RoundRobinLoadBalancer implements LoadBalancer {

    private final BackendRegistry registry;

    // AtomicInteger: many request threads call getAndIncrement() at once; each gets a unique number, no lock.
    private final AtomicInteger counter;

    public RoundRobinLoadBalancer(BackendRegistry registry) {
        this(registry, 0);
    }

    // Package-private so a test can start the counter near Integer.MAX_VALUE and prove overflow is handled.
    RoundRobinLoadBalancer(BackendRegistry registry, int initialCounter) {
        this.registry = registry;
        this.counter = new AtomicInteger(initialCounter);
    }

    @Override
    public Optional<Backend> choose(RequestContext ctx) {
        List<Backend> candidates = registry.eligible(ctx);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        // After ~2 billion requests the int wraps to a NEGATIVE number. "%" would give a negative index
        // and crash; Math.floorMod always returns 0..size-1, so overflow is harmless.
        int index = Math.floorMod(counter.getAndIncrement(), candidates.size());
        return Optional.of(candidates.get(index));
    }
}
