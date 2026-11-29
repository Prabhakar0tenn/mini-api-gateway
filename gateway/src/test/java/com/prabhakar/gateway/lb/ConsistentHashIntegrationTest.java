package com.prabhakar.gateway.lb;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "gateway.load-balancing.algorithm=CONSISTENT_HASH")
class ConsistentHashIntegrationTest {

    private static final StubBackend A = new StubBackend("A");
    private static final StubBackend B = new StubBackend("B");

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", A::url);
        registry.add("gateway.backends[1].url", B::url);
    }

    @AfterAll
    static void stop() {
        A.stop();
        B.stop();
    }

    @Value("${local.server.port}")
    private int port;

    @Test
    void sameApiKeyAlwaysReachesTheSameBackend() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        for (String apiKey : new String[] {"alice", "bob", "carol"}) {
            Set<String> backendsSeen = new HashSet<>();
            for (int i = 0; i < 5; i++) {
                HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello"))
                        .header("X-API-Key", apiKey).GET().build();
                backendsSeen.add(client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).body());
            }
            assertThat(backendsSeen).hasSize(1);
        }
    }
}
