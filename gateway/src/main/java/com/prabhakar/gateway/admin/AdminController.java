package com.prabhakar.gateway.admin;

import java.time.Duration;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.prabhakar.gateway.admin.AdminDtos.AddBackendRequest;
import com.prabhakar.gateway.admin.AdminDtos.BackendView;
import com.prabhakar.gateway.admin.AdminDtos.ConfigView;
import com.prabhakar.gateway.admin.AdminDtos.MetricsView;
import com.prabhakar.gateway.admin.AdminDtos.RateLimitView;
import com.prabhakar.gateway.admin.AdminDtos.SwitchLoadBalancerRequest;
import com.prabhakar.gateway.admin.AdminDtos.UpdateRateLimitRequest;
import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.lb.LoadBalancerManager;
import com.prabhakar.gateway.metrics.MetricsRegistry;
import com.prabhakar.gateway.ratelimit.RateLimitManager;
import com.prabhakar.gateway.ratelimit.RateLimitSettings;

/**
 * Operator endpoints. Protected by AdminKeyFilter (X-Admin-Key header).
 * The controller only translates HTTP <-> the existing managers; all real logic lives in those classes.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final BackendRegistry registry;
    private final LoadBalancerManager loadBalancers;
    private final RateLimitManager rateLimits;
    private final MetricsRegistry metrics;

    public AdminController(BackendRegistry registry, LoadBalancerManager loadBalancers, RateLimitManager rateLimits,
                           MetricsRegistry metrics) {
        this.registry = registry;
        this.loadBalancers = loadBalancers;
        this.rateLimits = rateLimits;
        this.metrics = metrics;
    }

    @GetMapping("/metrics")
    public MetricsView metrics() {
        return new MetricsView(metrics.snapshot(), backendViews());
    }

    @GetMapping("/backends")
    public List<BackendView> backends() {
        return backendViews();
    }

    @PostMapping("/backends")
    public ResponseEntity<BackendView> addBackend(@RequestBody AddBackendRequest request) {
        int weight = request.weight() == null ? 1 : request.weight();
        // add() validates url and weight and throws IllegalArgumentException, which becomes a 400.
        Backend created = registry.add(request.url(), weight);
        return ResponseEntity.status(HttpStatus.CREATED).body(BackendView.from(created));
    }

    @DeleteMapping("/backends/{id}")
    public ResponseEntity<Void> removeBackend(@PathVariable String id) {
        return registry.remove(id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @GetMapping("/config")
    public ConfigView config() {
        RateLimitSettings s = rateLimits.settings();
        return new ConfigView(loadBalancers.activeAlgorithm().name(),
                new RateLimitView(s.algorithm().name(), s.capacity(), s.refillPerSecond(), s.windowLimit(),
                        s.window().toMillis() / 1000.0));
    }

    @PutMapping("/lb")
    public ConfigView switchLoadBalancer(@RequestBody SwitchLoadBalancerRequest request) {
        if (request.algorithm() == null) {
            throw new IllegalArgumentException("algorithm is required");
        }
        loadBalancers.switchTo(request.algorithm());
        return config();
    }

    @PutMapping("/ratelimit")
    public ConfigView updateRateLimit(@RequestBody UpdateRateLimitRequest request) {
        RateLimitSettings current = rateLimits.settings();
        Duration window = request.windowSeconds() != null
                ? Duration.ofMillis(Math.round(request.windowSeconds() * 1000))
                : current.window();
        RateLimitSettings updated = new RateLimitSettings(
                request.algorithm() != null ? request.algorithm() : current.algorithm(),
                request.capacity() != null ? request.capacity() : current.capacity(),
                request.refillPerSecond() != null ? request.refillPerSecond() : current.refillPerSecond(),
                request.windowLimit() != null ? request.windowLimit() : current.windowLimit(),
                window);
        // Throws IllegalArgumentException (-> 400) for invalid numbers and leaves the old limiter untouched.
        rateLimits.reconfigure(updated);
        return config();
    }

    private List<BackendView> backendViews() {
        return registry.all().stream().map(BackendView::from).toList();
    }
}
