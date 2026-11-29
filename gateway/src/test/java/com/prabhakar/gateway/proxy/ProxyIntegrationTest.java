package com.prabhakar.gateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

/** Starts the real gateway on a random port in front of two stub backends and sends real HTTP requests. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProxyIntegrationTest {

    // Started in a static block because @DynamicPropertySource runs before the Spring context is created.
    private static final StubBackend STUB_A = new StubBackend("A");
    private static final StubBackend STUB_B = new StubBackend("B");

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", STUB_A::url);
        registry.add("gateway.backends[1].url", STUB_B::url);
    }

    @AfterAll
    static void stopStubs() {
        STUB_A.stop();
        STUB_B.stop();
    }

    @Value("${local.server.port}")
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String pathAndQuery, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + pathAndQuery));
        builder.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        return client.send(builder.build(), BodyHandlers.ofString());
    }

    @Test
    void roundRobinsAcrossBackends() throws Exception {
        List<String> answers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            answers.add(send("GET", "/api/hello", null).body());
        }

        // Which backend goes first depends on earlier tests; what matters is strict alternation.
        assertThat(answers).containsAnyOf("A", "B");
        for (int i = 1; i < answers.size(); i++) {
            assertThat(answers.get(i)).isNotEqualTo(answers.get(i - 1));
        }
    }

    @Test
    void preservesMethodPathQueryBodyAndAddsHeaders() throws Exception {
        HttpResponse<String> response = send("POST", "/api/echo?name=a%20b&x=1", "hello body");
        StubBackend target = response.body().equals("A") ? STUB_A : STUB_B;

        StubBackend.Received seen = target.last();
        assertThat(seen.method()).isEqualTo("POST");
        assertThat(seen.uri()).isEqualTo("/api/echo?name=a%20b&x=1");
        assertThat(seen.body()).isEqualTo("hello body");
        assertThat(seen.headers().get("X-Forwarded-For")).contains("127.0.0.1");
        assertThat(seen.headers().get("X-Request-Id")).isNotBlank();

        assertThat(response.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(response.headers().firstValue("X-Stub-Header")).contains("stub-value");
    }

    @Test
    void passesBackendErrorStatusThrough() throws Exception {
        STUB_A.respondWithStatus(418);
        STUB_B.respondWithStatus(418);
        try {
            assertThat(send("GET", "/api/teapot", null).statusCode()).isEqualTo(418);
        } finally {
            STUB_A.respondWithStatus(200);
            STUB_B.respondWithStatus(200);
        }
    }

    @Test
    void keepsClientSuppliedRequestId() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello"))
                .header("X-Request-Id", "trace-123").GET().build();

        HttpResponse<String> response = client.send(request, BodyHandlers.ofString());

        assertThat(response.headers().firstValue("X-Request-Id")).contains("trace-123");
    }
}
