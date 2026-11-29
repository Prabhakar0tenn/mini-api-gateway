package com.prabhakar.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

/** The loopback addresses are on the allow list, so the right key works (and a wrong one is still 401). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.admin.api-key=test-key",
        "gateway.admin.allowed-ips=127.0.0.1,0:0:0:0:0:0:0:1",
        "gateway.backends="
})
class AdminIpAllowedIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    private int call(String key) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/backends"))
                .header("X-Admin-Key", key).GET().build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
        return response.statusCode();
    }

    @Test
    void allowedAddressStillNeedsTheKey() throws Exception {
        assertThat(call("test-key")).isEqualTo(200);
        assertThat(call("wrong")).isEqualTo(401);
    }
}
