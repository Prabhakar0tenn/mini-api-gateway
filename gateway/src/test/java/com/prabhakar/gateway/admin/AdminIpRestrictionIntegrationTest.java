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

/** Right key, wrong network address: still refused. The test client connects from 127.0.0.1 / ::1. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.admin.api-key=test-key",
        "gateway.admin.allowed-ips=10.9.9.9",
        "gateway.backends="
})
class AdminIpRestrictionIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    @Test
    void correctKeyFromANonAllowedAddressIsRefused() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/backends"))
                .header("X-Admin-Key", "test-key").GET().build();

        HttpResponse<String> response = HttpClient.newHttpClient().send(request, BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("not available from this address");
    }
}
