package com.prabhakar.gateway.admin;

import java.util.List;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.lb.LoadBalancingAlgorithm;
import com.prabhakar.gateway.metrics.MetricsSnapshot;
import com.prabhakar.gateway.ratelimit.RateLimitAlgorithm;

/** Request and response bodies of the admin API, kept together so the JSON shapes are easy to find. */
final class AdminDtos {

    private AdminDtos() {
    }

    // ----- requests -----

    /** weight is optional (defaults to 1). */
    record AddBackendRequest(String url, Integer weight) {
    }

    record SwitchLoadBalancerRequest(LoadBalancingAlgorithm algorithm) {
    }

    /** Every field is optional: whatever is missing keeps its current value. windowSeconds may be fractional. */
    record UpdateRateLimitRequest(RateLimitAlgorithm algorithm, Long capacity, Double refillPerSecond,
                                  Long windowLimit, Double windowSeconds) {
    }

    // ----- responses -----

    record BackendView(String id, String url, int weight, String health, boolean ejected, String circuit,
                       boolean available, int activeConnections, long totalRequests, long totalFailures,
                       int consecutiveFailures) {

        static BackendView from(Backend b) {
            return new BackendView(b.id(), b.url().toString(), b.weight(), b.state().name(), b.isEjected(),
                    b.circuitBreaker().state().name(), b.isAvailable(), b.activeConnections().get(),
                    b.totalRequests(), b.totalFailures(), b.consecutiveFailures().get());
        }
    }

    record MetricsView(MetricsSnapshot gateway, List<BackendView> backends) {
    }

    record ConfigView(String loadBalancer, RateLimitView rateLimit) {
    }

    record RateLimitView(String algorithm, long capacity, double refillPerSecond, long windowLimit,
                         double windowSeconds) {
    }

    record ErrorView(int status, String error) {
    }
}
