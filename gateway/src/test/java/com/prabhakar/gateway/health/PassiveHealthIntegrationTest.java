package com.prabhakar.gateway.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

/** Active pings are OFF (test default); only real traffic can eject a backend here. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.health.passive.consecutive-failures=3",
        "gateway.health.passive.ejection-time=30s",
        "gateway.rate-limit.enabled=false"
})
class PassiveHealthIntegrationTest {

    private static final StubBackend GOOD = new StubBackend("GOOD");
    private static final StubBackend BAD = new StubBackend("BAD");

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", GOOD::url);
        registry.add("gateway.backends[1].url", BAD::url);
    }

    @AfterAll
    static void stop() {
        GOOD.stop();
        BAD.stop();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private BackendRegistry registry;

    private HttpResponse<String> get() throws Exception {
        // POST on purpose: POST is never retried, so each request really lands on the backend chosen by round robin.
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello"))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    @Test
    void backendReturning5xxThreeTimesInARowIsEjected() throws Exception {
        BAD.respondWithStatus(500);
        Backend bad = registry.all().get(1);

        // Round robin alternates GOOD, BAD, GOOD, BAD, GOOD, BAD: BAD fails 3 times in a row on its 3rd turn.
        int badAnswers = 0;
        for (int i = 0; i < 6; i++) {
            if (get().statusCode() == 500) {
                badAnswers++;
            }
        }
        assertThat(badAnswers).isEqualTo(3);
        assertThat(bad.isEjected()).isTrue();

        // From now on BAD is skipped, so every request is served by GOOD.
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = get();
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("GOOD");
        }
    }
}
