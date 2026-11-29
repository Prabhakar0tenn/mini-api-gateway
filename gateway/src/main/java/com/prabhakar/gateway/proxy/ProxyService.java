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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.prabhakar.gateway.config.GatewayProperties;
import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.PassiveHealthPolicy;
import com.prabhakar.gateway.lb.LoadBalancerManager;
import com.prabhakar.gateway.lb.RequestContext;

/** Core of the gateway: pick a backend, forward the request, translate failures into 502/503/504. */
@Service
public class ProxyService {

    private final HttpClient httpClient;
    private final LoadBalancerManager loadBalancers;
    private final PassiveHealthPolicy passiveHealth;
    private final GatewayProperties properties;

    public ProxyService(HttpClient httpClient, LoadBalancerManager loadBalancers,
                        PassiveHealthPolicy passiveHealth, GatewayProperties properties) {
        this.httpClient = httpClient;
        this.loadBalancers = loadBalancers;
        this.passiveHealth = passiveHealth;
        this.properties = properties;
    }

    public ProxyResponse forward(ProxyRequest request) {
        RequestContext ctx = RequestContext.of(request.clientIp(), request.apiKey(), request.method(),
                request.pathAndQuery());

        Backend backend = loadBalancers.current().choose(ctx)
                .orElseThrow(() -> new ProxyException(503, "No healthy backend available"));

        // Build first: a request we cannot even construct (bad header value, unsupported method) is the client's fault.
        HttpRequest backendRequest;
        try {
            backendRequest = buildBackendRequest(backend, request);
        } catch (IllegalArgumentException e) {
            throw new ProxyException(400, "Request cannot be forwarded: " + e.getMessage(), e);
        }

        // Count the request as "in flight" BEFORE sending, and always undo it in finally.
        // If we forgot the finally, an exception would leak the counter and least-connections would go wrong.
        backend.activeConnections().incrementAndGet();
        backend.recordRequest();
        try {
            HttpResponse<byte[]> response = httpClient.send(backendRequest, BodyHandlers.ofByteArray());
            // A 5xx answer means the backend is in trouble, so it counts towards passive ejection.
            // (4xx is the client's mistake, not the backend's.)
            if (response.statusCode() >= 500) {
                passiveHealth.recordFailure(backend);
            } else {
                passiveHealth.recordSuccess(backend);
            }
            return new ProxyResponse(response.statusCode(),
                    ProxyHeaders.responseHeadersToForward(response.headers().map()),
                    response.body(), backend.id());
        } catch (HttpTimeoutException e) {
            // Covers both connect timeout and request timeout.
            passiveHealth.recordFailure(backend);
            throw new ProxyException(504, "Backend " + backend.id() + " timed out", e);
        } catch (IOException e) {
            passiveHealth.recordFailure(backend);
            throw new ProxyException(502, "Could not reach backend " + backend.id(), e);
        } catch (InterruptedException e) {
            // Someone cancelled our thread. Restore the flag so callers up the stack can see it.
            Thread.currentThread().interrupt();
            throw new ProxyException(502, "Request interrupted while calling " + backend.id(), e);
        } finally {
            backend.activeConnections().decrementAndGet();
        }
    }

    private HttpRequest buildBackendRequest(Backend backend, ProxyRequest request) {
        URI target = URI.create(backend.url() + request.pathAndQuery());

        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(properties.proxy().requestTimeout())
                .method(request.method(), bodyPublisher(request.body()));

        ProxyHeaders.requestHeadersToForward(request.headers())
                .forEach((name, values) -> values.forEach(value -> builder.header(name, value)));

        builder.setHeader("X-Forwarded-For", forwardedFor(request));
        builder.setHeader("X-Request-Id", request.requestId());
        return builder.build();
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
