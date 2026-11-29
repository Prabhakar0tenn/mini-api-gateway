package com.prabhakar.gateway.lb;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;
import com.prabhakar.gateway.support.StubBackend;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.load-balancing.algorithm=LEAST_CONNECTIONS",
        "gateway.rate-limit.enabled=false"
})
class LeastConnectionsIntegrationTest {

    private static final StubBackend SLOW = new StubBackend("SLOW");
    private static final StubBackend FAST = new StubBackend("FAST");

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", SLOW::url);
        registry.add("gateway.backends[1].url", FAST::url);
    }

    @AfterAll
    static void stop() {
        SLOW.stop();
        FAST.stop();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private BackendRegistry registry;

    private HttpResponse<String> get() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello")).GET().build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    @Test
    void trafficAvoidsTheBusyBackendAndCountersReturnToZero() throws Exception {
        SLOW.delayResponsesBy(1500);
        Backend slowBackend = registry.all().get(0);

        // Both backends idle: the tie-break picks the first one (SLOW), and the request stays in flight 1.5 s.
        CompletableFuture<HttpResponse<String>> inFlight = CompletableFuture.supplyAsync(() -> {
            try {
                return get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        waitUntil(() -> slowBackend.activeConnections().get() == 1);
        assertThat(slowBackend.activeConnections().get()).isEqualTo(1);

        // While SLOW has one active request, every new request must go to FAST.
        for (int i = 0; i < 5; i++) {
            assertThat(get().body()).isEqualTo("FAST");
        }

        assertThat(inFlight.get().body()).isEqualTo("SLOW");
        waitUntil(() -> slowBackend.activeConnections().get() == 0);
        assertThat(slowBackend.activeConnections().get()).isZero(); // decremented in finally
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }
}
