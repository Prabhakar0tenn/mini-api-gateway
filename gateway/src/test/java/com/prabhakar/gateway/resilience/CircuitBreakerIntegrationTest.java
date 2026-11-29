package com.prabhakar.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.resilience.CircuitBreaker.State;
import com.prabhakar.gateway.support.StubBackend;

/** Full life cycle of one breaker through real HTTP: CLOSED -> OPEN (fail fast) -> HALF_OPEN probe -> CLOSED. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limit.enabled=false",
        "gateway.health.passive.consecutive-failures=1000",
        "gateway.resilience.circuit-breaker.window-size=4",
        "gateway.resilience.circuit-breaker.minimum-calls=2",
        "gateway.resilience.circuit-breaker.failure-rate-percent=50",
        "gateway.resilience.circuit-breaker.open-duration=400ms",
        "gateway.resilience.circuit-breaker.half-open-probes=1"
})
class CircuitBreakerIntegrationTest {

    private static final StubBackend STUB = new StubBackend("S");

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", STUB::url);
    }

    @AfterAll
    static void stop() {
        STUB.stop();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private BackendRegistry registry;

    // POST is never retried, so every call below is exactly one try
    private HttpResponse<String> post() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/order"))
                .POST(BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    @Test
    void opensFailsFastThenRecoversThroughAProbe() throws Exception {
        CircuitBreaker breaker = registry.all().get(0).circuitBreaker();
        STUB.respondWithStatus(500);

        // two failures reach the minimum of 2 calls at 100% failure rate: the circuit opens
        assertThat(post().statusCode()).isEqualTo(500);
        assertThat(post().statusCode()).isEqualTo(500);
        assertThat(breaker.state()).isEqualTo(State.OPEN);

        // OPEN: the gateway answers 503 immediately and does NOT bother the backend any more
        int hitsWhileOpen = STUB.hits();
        HttpResponse<String> failFast = post();
        assertThat(failFast.statusCode()).isEqualTo(503);
        assertThat(STUB.hits()).isEqualTo(hitsWhileOpen);

        // the backend heals; after the open duration one probe goes through and closes the circuit
        STUB.respondWithStatus(200);
        Thread.sleep(500);
        HttpResponse<String> probe = post();
        assertThat(probe.statusCode()).isEqualTo(200);
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(post().statusCode()).isEqualTo(200);
    }
}
