package com.prabhakar.gateway.lb;

import java.util.Optional;

import com.prabhakar.gateway.health.Backend;

/**
 * Strategy pattern: each load-balancing algorithm is one implementation of this interface.
 * The proxy only knows this interface, so algorithms can be swapped without touching proxy code.
 */
public interface LoadBalancer {

    /** Picks a backend for this request, or empty if no eligible backend exists. */
    Optional<Backend> choose(RequestContext ctx);
}
