package com.prabhakar.gateway.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import com.prabhakar.gateway.lb.LoadBalancingAlgorithm;
import com.prabhakar.gateway.ratelimit.RateLimitAlgorithm;

/**
 * All gateway settings, bound from the "gateway.*" keys in application.yml.
 * Records are immutable, so config can never change under our feet while requests are running.
 * (Settings that must change at runtime, like the LB algorithm, live in separate holder objects.)
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(
        @DefaultValue Proxy proxy,
        @DefaultValue LoadBalancing loadBalancing,
        @DefaultValue RateLimit rateLimit,
        @DefaultValue Health health,
        @DefaultValue Resilience resilience,
        @DefaultValue Admin admin,
        List<BackendEntry> backends) {

    public GatewayProperties {
        // Never hand out a null / mutable list.
        backends = backends == null ? List.of() : List.copyOf(backends);
    }

    public record Proxy(
            @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("10s") Duration requestTimeout,
            @DefaultValue("1MB") DataSize maxRequestBody) {
    }

    public record LoadBalancing(
            @DefaultValue("ROUND_ROBIN") LoadBalancingAlgorithm algorithm,
            @DefaultValue("100") int virtualNodes) {
    }

    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("TOKEN_BUCKET") RateLimitAlgorithm algorithm,
            @DefaultValue TokenBucket tokenBucket,
            @DefaultValue SlidingWindow slidingWindow,
            @DefaultValue("60s") Duration cleanupInterval) {
    }

    public record TokenBucket(@DefaultValue("100") long capacity, @DefaultValue("50") double refillPerSecond) {
    }

    public record SlidingWindow(@DefaultValue("100") long limit, @DefaultValue("1s") Duration window) {
    }

    public record Health(@DefaultValue Active active, @DefaultValue Passive passive) {

        /** Scheduled pings. unhealthyThreshold = K failures in a row, healthyThreshold = M successes in a row. */
        public record Active(
                @DefaultValue("true") boolean enabled,
                @DefaultValue("5s") Duration interval,
                @DefaultValue("1s") Duration timeout,
                @DefaultValue("/health") String path,
                @DefaultValue("3") int unhealthyThreshold,
                @DefaultValue("2") int healthyThreshold) {
        }

        /** Real-traffic check: eject a backend after N consecutive proxied failures. */
        public record Passive(
                @DefaultValue("3") int consecutiveFailures,
                @DefaultValue("30s") Duration ejectionTime,
                @DefaultValue("50") int maxEjectionPercent) {
        }
    }

    public record Resilience(@DefaultValue CircuitBreaker circuitBreaker, @DefaultValue Retry retry) {

        /** One breaker per backend. See CircuitBreakerSettings for the meaning of each value. */
        public record CircuitBreaker(
                @DefaultValue("10") int windowSize,
                @DefaultValue("5") int minimumCalls,
                @DefaultValue("50") int failureRatePercent,
                @DefaultValue("10s") Duration openDuration,
                @DefaultValue("3") int halfOpenProbes) {
        }

        public record Retry(
                @DefaultValue("3") int maxAttempts,
                @DefaultValue("50ms") Duration initialBackoff,
                @DefaultValue("2.0") double multiplier,
                @DefaultValue("1s") Duration maxBackoff) {
        }
    }

    /**
     * @param apiKey     empty = admin API disabled (every /admin request gets 403)
     * @param allowedIps optional exact IP addresses allowed to call /admin (compared with the TCP peer address,
     *                   which a client cannot fake like a header). Empty = no IP restriction.
     */
    public record Admin(@DefaultValue("") String apiKey, List<String> allowedIps) {

        public Admin {
            allowedIps = allowedIps == null ? List.of() : List.copyOf(allowedIps);
        }
    }

    public record BackendEntry(String url, @DefaultValue("1") int weight) {
    }
}
