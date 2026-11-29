package com.prabhakar.gateway.health;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.prabhakar.gateway.common.SystemTimeSource;
import com.prabhakar.gateway.common.TimeSource;
import com.prabhakar.gateway.lb.RequestContext;
import com.prabhakar.gateway.resilience.CircuitBreaker;
import com.prabhakar.gateway.resilience.CircuitBreakerSettings;

/**
 * The single source of truth for "which backends exist".
 *
 * Reads happen on EVERY request; writes (admin add/remove) are very rare. So we keep an
 * immutable list in a volatile field: readers get a consistent snapshot without any lock,
 * and writers build a new list and swap it in.
 */
public class BackendRegistry {

    private final TimeSource time;
    private final CircuitBreakerSettings circuitBreakerSettings;
    private final AtomicInteger idSequence = new AtomicInteger();

    // Immutable list swapped atomically. Readers never see a half-updated list.
    private volatile List<Backend> backends = List.of();

    public BackendRegistry(TimeSource time, CircuitBreakerSettings circuitBreakerSettings) {
        this.time = time;
        this.circuitBreakerSettings = circuitBreakerSettings;
    }

    public BackendRegistry(TimeSource time) {
        this(time, CircuitBreakerSettings.defaults());
    }

    /** Convenience for tests that do not care about time. Production code injects the shared TimeSource. */
    public BackendRegistry() {
        this(new SystemTimeSource());
    }

    /** Adds a backend and returns it. Throws IllegalArgumentException for a bad url or weight. */
    public Backend add(String url, int weight) {
        URI uri = parseUrl(url);
        if (weight < 1) {
            throw new IllegalArgumentException("weight must be >= 1");
        }
        String id = "backend-" + idSequence.incrementAndGet();
        // Every backend gets its OWN breaker: one failing server must not block the healthy ones.
        Backend backend = new Backend(id, uri, weight, time, new CircuitBreaker(id, circuitBreakerSettings, time));
        // synchronized is fine here: admin writes are rare and never on the request path.
        // It stops two concurrent adds from overwriting each other's new list.
        synchronized (this) {
            List<Backend> copy = new ArrayList<>(backends);
            copy.add(backend);
            backends = List.copyOf(copy);
        }
        return backend;
    }

    public boolean remove(String id) {
        synchronized (this) {
            List<Backend> copy = new ArrayList<>(backends);
            boolean removed = copy.removeIf(b -> b.id().equals(id));
            if (removed) {
                backends = List.copyOf(copy);
            }
            return removed;
        }
    }

    public Optional<Backend> findById(String id) {
        return backends.stream().filter(b -> b.id().equals(id)).findFirst();
    }

    /** All backends, healthy or not (immutable snapshot). */
    public List<Backend> all() {
        return backends;
    }

    /**
     * Backends the load balancer may choose from for this request: available, and not
     * already tried by this request (used by retries in step 5).
     */
    public List<Backend> eligible(RequestContext ctx) {
        List<Backend> snapshot = backends;
        List<Backend> result = new ArrayList<>(snapshot.size());
        for (Backend b : snapshot) {
            if (b.isAvailable() && !ctx.excludedBackendIds().contains(b.id())) {
                result.add(b);
            }
        }
        return result;
    }

    private static URI parseUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url is required");
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid url: " + url);
        }
        String scheme = uri.getScheme();
        if (uri.getHost() == null || scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("url must look like http://host:port");
        }
        // Drop any trailing slash so we can safely do url + "/api/hello" later.
        String s = uri.toString();
        return s.endsWith("/") ? URI.create(s.substring(0, s.length() - 1)) : uri;
    }
}
