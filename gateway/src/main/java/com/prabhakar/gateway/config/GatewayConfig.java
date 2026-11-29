package com.prabhakar.gateway.config;

import java.net.http.HttpClient;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executors;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.lb.LoadBalancer;
import com.prabhakar.gateway.lb.LoadBalancerManager;
import com.prabhakar.gateway.lb.LoadBalancingAlgorithm;
import com.prabhakar.gateway.lb.RoundRobinLoadBalancer;

/** Wires the plain Java objects together as Spring beans (constructor injection everywhere). */
@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfig {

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
    public BackendRegistry backendRegistry(GatewayProperties props) {
        BackendRegistry registry = new BackendRegistry();
        props.backends().forEach(b -> registry.add(b.url(), b.weight()));
        return registry;
    }

    @Bean
    public LoadBalancerManager loadBalancerManager(BackendRegistry registry, GatewayProperties props) {
        Map<LoadBalancingAlgorithm, LoadBalancer> strategies = new EnumMap<>(LoadBalancingAlgorithm.class);
        strategies.put(LoadBalancingAlgorithm.ROUND_ROBIN, new RoundRobinLoadBalancer(registry));
        return new LoadBalancerManager(strategies, props.loadBalancing().algorithm());
    }
}
