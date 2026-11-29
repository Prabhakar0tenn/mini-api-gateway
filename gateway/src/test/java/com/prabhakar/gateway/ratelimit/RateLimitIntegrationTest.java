package com.prabhakar.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limit.token-bucket.capacity=3",
        "gateway.rate-limit.token-bucket.refill-per-second=0.01" // effectively no refill during the test
})
class RateLimitIntegrationTest {

    private static final StubBackend STUB = new StubBackend("A");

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

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path, String apiKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (apiKey != null) {
            builder.header("X-API-Key", apiKey);
        }
        return client.send(builder.build(), BodyHandlers.ofString());
    }

    @Test
    void fourthRequestFromSameApiKeyGets429WithHeaders() throws Exception {
        HttpResponse<String> first = get("/api/hello", "key-one");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.headers().firstValue("X-RateLimit-Limit")).contains("3");
        assertThat(first.headers().firstValue("X-RateLimit-Remaining")).contains("2");

        get("/api/hello", "key-one");
        get("/api/hello", "key-one");
        int hitsBeforeRejection = STUB.hits();

        HttpResponse<String> rejected = get("/api/hello", "key-one");

        assertThat(rejected.statusCode()).isEqualTo(429);
        assertThat(rejected.headers().firstValue("Retry-After")).isPresent();
        assertThat(rejected.headers().firstValue("X-RateLimit-Limit")).contains("3");
        assertThat(rejected.headers().firstValue("X-RateLimit-Remaining")).contains("0");
        assertThat(rejected.body()).contains("Rate limit exceeded");
        // The rejected request must never reach the backend.
        assertThat(STUB.hits()).isEqualTo(hitsBeforeRejection);
    }

    @Test
    void differentApiKeysHaveSeparateBuckets() throws Exception {
        for (int i = 0; i < 3; i++) {
            get("/api/hello", "key-two");
        }
        assertThat(get("/api/hello", "key-two").statusCode()).isEqualTo(429);

        assertThat(get("/api/hello", "key-three").statusCode()).isEqualTo(200);
    }

    @Test
    void requestsWithoutApiKeyAreLimitedByIp() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(get("/api/hello", null).statusCode()).isEqualTo(200);
        }

        assertThat(get("/api/hello", null).statusCode()).isEqualTo(429);
    }
}
