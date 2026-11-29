package com.prabhakar.gateway.proxy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.prabhakar.gateway.config.GatewayProperties;
import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.PassiveHealthPolicy;
import com.prabhakar.gateway.lb.LoadBalancerManager;
import com.prabhakar.gateway.lb.RequestContext;
import com.prabhakar.gateway.resilience.RetryPolicy;

/**
 * Core of the gateway: pick a backend, forward the request, retry when it is safe,
 * and translate failures into 502/503/504.
 */
@Service
public class ProxyService {

    /** Result of ONE try on ONE backend: either a response (maybe a 5xx) or a gateway error. */
    private record Outcome(ProxyResponse response, ProxyException error) {

        boolean failed() {
            return error != null || response.status() >= 500;
        }
    }

    private final HttpClient httpClient;
    private final LoadBalancerManager loadBalancers;
    private final PassiveHealthPolicy passiveHealth;
    private final RetryPolicy retryPolicy;
    private final GatewayProperties properties;

    public ProxyService(HttpClient httpClient, LoadBalancerManager loadBalancers, PassiveHealthPolicy passiveHealth,
                        RetryPolicy retryPolicy, GatewayProperties properties) {
        this.httpClient = httpClient;
        this.loadBalancers = loadBalancers;
        this.passiveHealth = passiveHealth;
        this.retryPolicy = retryPolicy;
        this.properties = properties;
    }

    public ProxyResponse forward(ProxyRequest request) {
        Set<String> tried = new HashSet<>();  // backends this request already used
        Set<String> denied = new HashSet<>(); // backends whose circuit breaker refused this request
        Outcome last = null;
        int attempts = 0;

        while (true) {
            Backend backend = selectBackend(request, tried, denied);
            if (backend == null) {
                break; // nothing (else) to try
            }

            // Build before asking the breaker for permission: a request we cannot even construct (bad header
            // value, unsupported method) is the client's fault and must not consume a circuit probe slot.
            HttpRequest backendRequest = buildBackendRequest(backend, request);

            if (!backend.circuitBreaker().tryAcquirePermission()) {
                // Lost a race for a HALF_OPEN probe slot (or the circuit just opened). Not an attempt.
                denied.add(backend.id());
                continue;
            }

            attempts++;
            tried.add(backend.id());
            last = attempt(backend, backendRequest);

            if (!last.failed()) {
                return withAttempts(last.response(), attempts);
            }
            if (!retryPolicy.canRetry(request.method(), attempts) || !pause(retryPolicy.backoff(attempts))) {
                break;
            }
        }

        if (last == null) {
            throw new ProxyException(503, "No healthy backend available");
        }
        if (last.error() != null) {
            throw last.error();
        }
        // Retries used up (or not allowed) and the backend answered with a 5xx: pass that answer on.
        return withAttempts(last.response(), attempts);
    }

    /**
     * Prefer a backend this request has not used yet ("retry on a different backend").
     * If every other backend is unavailable, fall back to a backend already tried, if it is still allowed.
     */
    private Backend selectBackend(ProxyRequest request, Set<String> tried, Set<String> denied) {
        Set<String> excluded = new HashSet<>(tried);
        excluded.addAll(denied);
        Optional<Backend> chosen = loadBalancers.current().choose(context(request, excluded));
        if (chosen.isEmpty() && !tried.isEmpty()) {
            chosen = loadBalancers.current().choose(context(request, denied));
        }
        return chosen.orElse(null);
    }

    private static RequestContext context(ProxyRequest request, Set<String> excluded) {
        return new RequestContext(request.clientIp(), request.apiKey(), request.method(), request.pathAndQuery(),
                excluded);
    }

    private Outcome attempt(Backend backend, HttpRequest backendRequest) {
        // Count the request as "in flight" BEFORE sending, and always undo it in finally.
        // If we forgot the finally, an exception would leak the counter and least-connections would go wrong.
        backend.activeConnections().incrementAndGet();
        backend.recordRequest();
        try {
            HttpResponse<byte[]> response = httpClient.send(backendRequest, BodyHandlers.ofByteArray());
            // A 5xx answer means the backend is in trouble. 4xx is the client's mistake, not the backend's.
            report(backend, response.statusCode() >= 500);
            return new Outcome(new ProxyResponse(response.statusCode(),
                    ProxyHeaders.responseHeadersToForward(response.headers().map()),
                    response.body(), backend.id(), 1), null);
        } catch (HttpTimeoutException e) {
            // Covers both connect timeout and request timeout.
            report(backend, true);
            return new Outcome(null, new ProxyException(504, "Backend " + backend.id() + " timed out", e));
        } catch (IOException e) {
            report(backend, true);
            return new Outcome(null, new ProxyException(502, "Could not reach backend " + backend.id(), e));
        } catch (InterruptedException e) {
            // Someone cancelled our thread. Restore the flag so callers up the stack can see it.
            Thread.currentThread().interrupt();
            // Every permission must be answered, otherwise a HALF_OPEN probe slot would be lost forever.
            backend.circuitBreaker().recordFailure();
            return new Outcome(null, new ProxyException(502, "Request interrupted while calling " + backend.id(), e));
        } finally {
            backend.activeConnections().decrementAndGet();
        }
    }

    /** Tells the circuit breaker and the passive health policy how the call went. */
    private void report(Backend backend, boolean failure) {
        if (failure) {
            backend.circuitBreaker().recordFailure();
            passiveHealth.recordFailure(backend);
        } else {
            backend.circuitBreaker().recordSuccess();
            passiveHealth.recordSuccess(backend);
        }
    }

    /** Waits before the next try. Returns false if the thread was interrupted (then we stop retrying). */
    private static boolean pause(Duration backoff) {
        try {
            Thread.sleep(backoff);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static ProxyResponse withAttempts(ProxyResponse response, int attempts) {
        return new ProxyResponse(response.status(), response.headers(), response.body(), response.backendId(),
                attempts);
    }

    private HttpRequest buildBackendRequest(Backend backend, ProxyRequest request) {
        try {
            URI target = URI.create(backend.url() + request.pathAndQuery());

            HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                    .timeout(properties.proxy().requestTimeout())
                    .method(request.method(), bodyPublisher(request.body()));

            ProxyHeaders.requestHeadersToForward(request.headers())
                    .forEach((name, values) -> values.forEach(value -> builder.header(name, value)));

            builder.setHeader("X-Forwarded-For", forwardedFor(request));
            builder.setHeader("X-Request-Id", request.requestId());
            return builder.build();
        } catch (IllegalArgumentException e) {
            throw new ProxyException(400, "Request cannot be forwarded: " + e.getMessage(), e);
        }
    }

    private static BodyPublisher bodyPublisher(byte[] body) {
        return body == null || body.length == 0 ? BodyPublishers.noBody() : BodyPublishers.ofByteArray(body);
    }

    /** Append our client's IP to any existing chain ("client, proxy1, ..."). */
    private static String forwardedFor(ProxyRequest request) {
        List<String> existing = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : request.headers().entrySet()) {
            if (e.getKey().equalsIgnoreCase("X-Forwarded-For")) {
                existing.addAll(e.getValue());
            }
        }
        existing.add(request.clientIp());
        return String.join(", ", existing);
    }
}
