package com.prabhakar.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

/** Retry behaviour with ONE backend. Breaker and passive ejection are effectively disabled to isolate retries. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limit.enabled=false",
        "gateway.health.passive.consecutive-failures=1000",
        "gateway.resilience.circuit-breaker.window-size=1000",
        "gateway.resilience.circuit-breaker.minimum-calls=1000",
        "gateway.resilience.retry.max-attempts=3",
        "gateway.resilience.retry.initial-backoff=1ms"
})
class RetryIntegrationTest {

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

    private int hitsBefore;

    @BeforeEach
    void reset() {
        STUB.failNext(0);
        hitsBefore = STUB.hits();
    }

    private HttpResponse<String> send(String method) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/thing"))
                .method(method, BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    @Test
    void getIsRetriedUntilItSucceeds() throws Exception {
        STUB.failNext(2);

        HttpResponse<String> response = send("GET");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Gateway-Attempts")).contains("3");
        assertThat(STUB.hits() - hitsBefore).isEqualTo(3);
    }

    @Test
    void getGivesUpAfterMaxAttemptsAndPassesTheLastErrorThrough() throws Exception {
        STUB.failNext(10);

        HttpResponse<String> response = send("GET");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.headers().firstValue("X-Gateway-Attempts")).contains("3");
        assertThat(STUB.hits() - hitsBefore).isEqualTo(3);
    }

    @Test
    void postIsNeverRetried() throws Exception {
        STUB.failNext(1);

        HttpResponse<String> response = send("POST");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.headers().firstValue("X-Gateway-Attempts")).contains("1");
        assertThat(STUB.hits() - hitsBefore).isEqualTo(1);
    }

    @Test
    void putAndDeleteAreRetriedLikeGet() throws Exception {
        STUB.failNext(1);
        assertThat(send("PUT").statusCode()).isEqualTo(200);

        STUB.failNext(1);
        assertThat(send("DELETE").statusCode()).isEqualTo(200);
    }

    @Test
    void successOnFirstTryIsReportedAsOneAttempt() throws Exception {
        HttpResponse<String> response = send("GET");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Gateway-Attempts")).contains("1");
    }
}
