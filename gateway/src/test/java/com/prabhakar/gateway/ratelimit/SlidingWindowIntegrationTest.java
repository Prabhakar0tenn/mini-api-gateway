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
        "gateway.rate-limit.algorithm=SLIDING_WINDOW",
        "gateway.rate-limit.sliding-window.limit=3",
        "gateway.rate-limit.sliding-window.window=60s"
})
class SlidingWindowIntegrationTest {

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

    private HttpResponse<String> get(String apiKey) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello"))
                .header("X-API-Key", apiKey).GET().build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    @Test
    void fourthRequestInTheWindowGets429WithHeaders() throws Exception {
        HttpResponse<String> first = get("sw-one");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.headers().firstValue("X-RateLimit-Limit")).contains("3");
        assertThat(first.headers().firstValue("X-RateLimit-Remaining")).contains("2");

        get("sw-one");
        get("sw-one");
        int hitsBefore = STUB.hits();

        HttpResponse<String> rejected = get("sw-one");

        assertThat(rejected.statusCode()).isEqualTo(429);
        assertThat(Long.parseLong(rejected.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 120L);
        assertThat(rejected.headers().firstValue("X-RateLimit-Remaining")).contains("0");
        assertThat(STUB.hits()).isEqualTo(hitsBefore); // never reached the backend
    }

    @Test
    void otherKeysAreNotAffected() throws Exception {
        for (int i = 0; i < 3; i++) {
            get("sw-two");
        }
        assertThat(get("sw-two").statusCode()).isEqualTo(429);

        assertThat(get("sw-three").statusCode()).isEqualTo(200);
    }
}
