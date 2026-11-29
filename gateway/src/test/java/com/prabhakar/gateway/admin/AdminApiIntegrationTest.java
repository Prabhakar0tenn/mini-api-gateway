package com.prabhakar.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.admin.api-key=test-key"
})
class AdminApiIntegrationTest {

    private static final String KEY = "test-key";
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

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> call(String method, String path, String body, String adminKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (adminKey != null) {
            builder.header("X-Admin-Key", adminKey);
        }
        return client.send(builder.build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> admin(String method, String path, String body) throws Exception {
        return call(method, path, body, KEY);
    }

    private HttpResponse<String> proxy(String apiKey) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello"))
                .header("X-API-Key", apiKey).GET().build();
        return client.send(request, BodyHandlers.ofString());
    }

    private static long number(String json, String field) {
        Matcher m = Pattern.compile("\"" + field + "\"\\s*:\\s*(\\d+)").matcher(json);
        assertThat(m.find()).as("field " + field + " in " + json).isTrue();
        return Long.parseLong(m.group(1));
    }

    // ---------- security ----------

    @Test
    void adminApiRequiresTheCorrectKey() throws Exception {
        assertThat(call("GET", "/admin/backends", null, null).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/admin/backends", null, "wrong").statusCode()).isEqualTo(401);
        assertThat(call("GET", "/admin/metrics", null, "test-ke").statusCode()).isEqualTo(401);
        assertThat(call("GET", "/admin/backends", null, KEY).statusCode()).isEqualTo(200);
    }

    @Test
    void proxyTrafficDoesNotNeedTheAdminKey() throws Exception {
        assertThat(proxy("no-admin-needed").statusCode()).isEqualTo(200);
    }

    // ---------- backends ----------

    @Test
    void listsBackendsWithStateCircuitAndCounters() throws Exception {
        HttpResponse<String> response = admin("GET", "/admin/backends", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains(STUB.url()).contains("\"health\":\"HEALTHY\"")
                .contains("\"circuit\":\"CLOSED\"").contains("\"activeConnections\":0");
    }

    @Test
    void addsAndRemovesABackendAtRuntime() throws Exception {
        HttpResponse<String> created = admin("POST", "/admin/backends", "{\"url\":\"http://localhost:9\",\"weight\":3}");
        assertThat(created.statusCode()).isEqualTo(201);
        Matcher id = Pattern.compile("\"id\":\"(backend-\\d+)\"").matcher(created.body());
        assertThat(id.find()).isTrue();
        String backendId = id.group(1);
        try {
            assertThat(created.body()).contains("\"weight\":3");
            assertThat(admin("GET", "/admin/backends", null).body()).contains(backendId);
        } finally {
            assertThat(admin("DELETE", "/admin/backends/" + backendId, null).statusCode()).isEqualTo(204);
        }
        assertThat(admin("GET", "/admin/backends", null).body()).doesNotContain(backendId);
        assertThat(admin("DELETE", "/admin/backends/" + backendId, null).statusCode()).isEqualTo(404);
    }

    @Test
    void rejectsInvalidBackends() throws Exception {
        assertThat(admin("POST", "/admin/backends", "{\"url\":\"not a url\"}").statusCode()).isEqualTo(400);
        assertThat(admin("POST", "/admin/backends", "{\"url\":\"http://localhost:9\",\"weight\":0}").statusCode())
                .isEqualTo(400);
        assertThat(admin("POST", "/admin/backends", "{\"weight\":1}").statusCode()).isEqualTo(400);
        assertThat(admin("POST", "/admin/backends", "this is not json").statusCode()).isEqualTo(400);
    }

    // ---------- load balancer ----------

    @Test
    void switchesTheLoadBalancingAlgorithmAtRuntime() throws Exception {
        try {
            HttpResponse<String> switched = admin("PUT", "/admin/lb", "{\"algorithm\":\"LEAST_CONNECTIONS\"}");
            assertThat(switched.statusCode()).isEqualTo(200);
            assertThat(switched.body()).contains("\"loadBalancer\":\"LEAST_CONNECTIONS\"");
            assertThat(admin("GET", "/admin/config", null).body()).contains("LEAST_CONNECTIONS");

            assertThat(admin("PUT", "/admin/lb", "{\"algorithm\":\"RANDOM\"}").statusCode()).isEqualTo(400);
            assertThat(admin("PUT", "/admin/lb", "{}").statusCode()).isEqualTo(400);
            assertThat(admin("GET", "/admin/config", null).body()).contains("LEAST_CONNECTIONS"); // unchanged
        } finally {
            admin("PUT", "/admin/lb", "{\"algorithm\":\"ROUND_ROBIN\"}");
        }
    }

    // ---------- rate limit + metrics ----------

    @Test
    void rateLimitCanBeChangedAtRuntimeAndMetricsCount429() throws Exception {
        long rateLimitedBefore = number(admin("GET", "/admin/metrics", null).body(), "rateLimited");
        try {
            HttpResponse<String> updated = admin("PUT", "/admin/ratelimit",
                    "{\"capacity\":2,\"refillPerSecond\":0.01}");
            assertThat(updated.statusCode()).isEqualTo(200);
            assertThat(updated.body()).contains("\"capacity\":2");

            assertThat(proxy("limited-client").statusCode()).isEqualTo(200);
            assertThat(proxy("limited-client").statusCode()).isEqualTo(200);
            assertThat(proxy("limited-client").statusCode()).isEqualTo(429);

            assertThat(admin("PUT", "/admin/ratelimit", "{\"capacity\":0}").statusCode()).isEqualTo(400);
            assertThat(admin("GET", "/admin/config", null).body()).contains("\"capacity\":2"); // invalid change ignored
        } finally {
            admin("PUT", "/admin/ratelimit", "{\"capacity\":1000,\"refillPerSecond\":1000}");
        }

        long rateLimitedAfter = number(admin("GET", "/admin/metrics", null).body(), "rateLimited");
        assertThat(rateLimitedAfter - rateLimitedBefore).isEqualTo(1);
    }

    @Test
    void switchesToTheSlidingWindowAlgorithmAtRuntime() throws Exception {
        try {
            HttpResponse<String> switched = admin("PUT", "/admin/ratelimit",
                    "{\"algorithm\":\"SLIDING_WINDOW\",\"windowLimit\":2,\"windowSeconds\":60}");
            assertThat(switched.statusCode()).isEqualTo(200);
            assertThat(switched.body()).contains("\"algorithm\":\"SLIDING_WINDOW\"").contains("\"windowLimit\":2")
                    .contains("\"windowSeconds\":60.0");

            assertThat(proxy("sliding-client").statusCode()).isEqualTo(200);
            assertThat(proxy("sliding-client").statusCode()).isEqualTo(200);
            assertThat(proxy("sliding-client").statusCode()).isEqualTo(429);

            assertThat(admin("PUT", "/admin/ratelimit", "{\"windowSeconds\":0.0001}").statusCode()).isEqualTo(400);
            assertThat(admin("PUT", "/admin/ratelimit", "{\"algorithm\":\"LEAKY_BUCKET\"}").statusCode())
                    .isEqualTo(400);
        } finally {
            admin("PUT", "/admin/ratelimit", "{\"algorithm\":\"TOKEN_BUCKET\",\"capacity\":1000,\"refillPerSecond\":1000}");
        }
    }

    @Test
    void metricsReportTrafficLatencyAndPerBackendStats() throws Exception {
        long before = number(admin("GET", "/admin/metrics", null).body(), "totalRequests");

        for (int i = 0; i < 5; i++) {
            assertThat(proxy("metrics-client").statusCode()).isEqualTo(200);
        }

        String json = admin("GET", "/admin/metrics", null).body();
        assertThat(number(json, "totalRequests") - before).isEqualTo(5);
        assertThat(json).contains("\"statusCodes\"").contains("\"200\":").contains("\"latencyMs\"")
                .contains("\"p50\"").contains("\"p95\"").contains("\"p99\"").contains("\"requestsPerSecond\"")
                .contains("\"backends\"").contains(STUB.url());
        assertThat(number(json, "uptimeSeconds")).isGreaterThanOrEqualTo(0);
    }
}
