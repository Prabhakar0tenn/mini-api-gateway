package com.prabhakar.gateway.health;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Pings GET {backend-url}{path}. Healthy means an HTTP 2xx answer within the timeout. */
public class HttpHealthProbe implements HealthProbe {

    private final HttpClient client;
    private final String path;
    private final Duration timeout;

    public HttpHealthProbe(HttpClient client, String path, Duration timeout) {
        this.client = client;
        this.path = path;
        this.timeout = timeout;
    }

    @Override
    public boolean isHealthy(Backend backend) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(backend.url() + path))
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (IOException | IllegalArgumentException e) {
            // Connection refused, reset, timeout, bad url: all mean "not healthy". Nothing to log per ping.
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
