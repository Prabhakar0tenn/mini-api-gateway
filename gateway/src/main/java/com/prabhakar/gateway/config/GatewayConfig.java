package com.prabhakar.gateway.config;

import java.net.http.HttpClient;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executors;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.prabhakar.gateway.common.SystemTimeSource;
import com.prabhakar.gateway.common.TimeSource;
import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.health.HealthChecker;
import com.prabhakar.gateway.health.HealthProbe;
import com.prabhakar.gateway.health.HttpHealthProbe;
import com.prabhakar.gateway.health.PassiveHealthPolicy;
import com.prabhakar.gateway.lb.ConsistentHashLoadBalancer;
import com.prabhakar.gateway.lb.LeastConnectionsLoadBalancer;
import com.prabhakar.gateway.lb.LoadBalancer;
import com.prabhakar.gateway.lb.LoadBalancerManager;
import com.prabhakar.gateway.lb.LoadBalancingAlgorithm;
import com.prabhakar.gateway.lb.RoundRobinLoadBalancer;
import com.prabhakar.gateway.lb.WeightedRoundRobinLoadBalancer;
import com.prabhakar.gateway.metrics.MetricsRegistry;
import com.prabhakar.gateway.ratelimit.RateLimitManager;
import com.prabhakar.gateway.ratelimit.RateLimitSettings;
import com.prabhakar.gateway.resilience.CircuitBreakerSettings;
import com.prabhakar.gateway.resilience.RetryPolicy;

/** Wires the plain Java objects together as Spring beans (constructor injection everywhere). */
@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfig {

    @Bean
    public TimeSource timeSource() {
        return new SystemTimeSource();
    }

    @Bean
    public RateLimitManager rateLimitManager(GatewayProperties props, TimeSource timeSource) {
        GatewayProperties.RateLimit rl = props.rateLimit();
        RateLimitSettings settings = new RateLimitSettings(rl.algorithm(),
                rl.tokenBucket().capacity(), rl.tokenBucket().refillPerSecond(),
                rl.slidingWindow().limit(), rl.slidingWindow().window());
        return new RateLimitManager(settings, timeSource);
    }

    @Bean
    public HttpClient gatewayHttpClient(GatewayProperties props) {
        return HttpClient.newBuilder()
                .connectTimeout(props.proxy().connectTimeout())
                // A gateway must pass 3xx responses to the client untouched, never follow them itself.
                .followRedirects(HttpClient.Redirect.NEVER)
                // HTTP/1.1 only: the JDK default tries an HTTP/2 upgrade on cleartext connections,
                // which adds complexity we do not need between the gateway and its backends.
                .version(HttpClient.Version.HTTP_1_1)
                // The client's internal tasks also run on virtual threads (cheap, no pool sizing to tune).
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    @Bean
    public BackendRegistry backendRegistry(GatewayProperties props, TimeSource timeSource) {
        GatewayProperties.Resilience.CircuitBreaker cb = props.resilience().circuitBreaker();
        CircuitBreakerSettings settings = new CircuitBreakerSettings(cb.windowSize(), cb.minimumCalls(),
                cb.failureRatePercent(), cb.openDuration(), cb.halfOpenProbes());
        BackendRegistry registry = new BackendRegistry(timeSource, settings);
        props.backends().forEach(b -> registry.add(b.url(), b.weight()));
        return registry;
    }

    @Bean
    public MetricsRegistry metricsRegistry(TimeSource timeSource) {
        return new MetricsRegistry(timeSource);
    }

    @Bean
    public RetryPolicy retryPolicy(GatewayProperties props) {
        GatewayProperties.Resilience.Retry retry = props.resilience().retry();
        return new RetryPolicy(retry.maxAttempts(), retry.initialBackoff(), retry.multiplier(), retry.maxBackoff());
    }

    @Bean
    public PassiveHealthPolicy passiveHealthPolicy(GatewayProperties props, BackendRegistry registry) {
        GatewayProperties.Health.Passive passive = props.health().passive();
        return new PassiveHealthPolicy(passive.consecutiveFailures(), passive.ejectionTime(), registry,
                passive.maxEjectionPercent());
    }

    @Bean(destroyMethod = "stop")
    public HealthChecker healthChecker(BackendRegistry registry, HttpClient httpClient, GatewayProperties props) {
        GatewayProperties.Health.Active active = props.health().active();
        HealthProbe probe = new HttpHealthProbe(httpClient, active.path(), active.timeout());
        HealthChecker checker = new HealthChecker(registry, probe, active.unhealthyThreshold(),
                active.healthyThreshold());
        if (active.enabled()) {
            checker.start(active.interval().toMillis());
        }
        return checker;
    }

    @Bean
    public LoadBalancerManager loadBalancerManager(BackendRegistry registry, GatewayProperties props) {
        Map<LoadBalancingAlgorithm, LoadBalancer> strategies = new EnumMap<>(LoadBalancingAlgorithm.class);
        strategies.put(LoadBalancingAlgorithm.ROUND_ROBIN, new RoundRobinLoadBalancer(registry));
        strategies.put(LoadBalancingAlgorithm.WEIGHTED_ROUND_ROBIN, new WeightedRoundRobinLoadBalancer(registry));
        strategies.put(LoadBalancingAlgorithm.LEAST_CONNECTIONS, new LeastConnectionsLoadBalancer(registry));
        strategies.put(LoadBalancingAlgorithm.CONSISTENT_HASH,
                new ConsistentHashLoadBalancer(registry, props.loadBalancing().virtualNodes()));
        return new LoadBalancerManager(strategies, props.loadBalancing().algorithm());
    }
}
