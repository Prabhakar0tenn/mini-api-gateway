package com.prabhakar.gateway.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

/**
 * The full failover story with real pings: kill a backend, traffic moves away;
 * kill all backends, clients get 503; bring a backend back, traffic returns.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.health.active.enabled=true",
        "gateway.health.active.interval=150ms",
        "gateway.health.active.timeout=300ms",
        "gateway.health.active.unhealthy-threshold=2",
        "gateway.health.active.healthy-threshold=2",
        "gateway.rate-limit.enabled=false"
})
class ActiveHealthIntegrationTest {

    private static StubBackend a = new StubBackend("A");
    private static StubBackend b = new StubBackend("B");
    private static final int PORT_A = a.port();

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", a::url);
        registry.add("gateway.backends[1].url", b::url);
    }

    @AfterAll
    static void stop() {
        a.stop();
        b.stop();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private BackendRegistry registry;

    private HttpResponse<String> get() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello")).GET().build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).as("condition became true in time").isTrue();
    }

    @Test
    void failsOverToTheSurvivorReturns503WhenAllAreDownAndRecovers() throws Exception {
        Backend backendA = registry.all().get(0);
        Backend backendB = registry.all().get(1);

        // 1. both up
        assertThat(get().statusCode()).isEqualTo(200);

        // 2. B dies: after K failed pings it is UNHEALTHY and every request lands on A
        b.stop();
        waitUntil(() -> backendB.state() == HealthState.UNHEALTHY);
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = get();
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("A");
        }

        // 3. A dies too: nothing left to route to
        a.stop();
        waitUntil(() -> backendA.state() == HealthState.UNHEALTHY);
        HttpResponse<String> noBackend = get();
        assertThat(noBackend.statusCode()).isEqualTo(503);
        assertThat(noBackend.body()).contains("No healthy backend");

        // 4. A comes back on the same port: after M good pings it serves traffic again
        a = new StubBackend("A", PORT_A);
        waitUntil(() -> backendA.state() == HealthState.HEALTHY);
        HttpResponse<String> recovered = get();
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(recovered.body()).isEqualTo("A");
    }
}
