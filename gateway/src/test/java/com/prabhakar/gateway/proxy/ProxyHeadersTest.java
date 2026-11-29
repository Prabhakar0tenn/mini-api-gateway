package com.prabhakar.gateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

class ProxyHeadersTest {

    private static Map<String, List<String>> headers(String... kv) {
        Map<String, List<String>> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < kv.length; i += 2) {
            map.put(kv[i], List.of(kv[i + 1]));
        }
        return map;
    }

    @Test
    void stripsHopByHopRequestHeaders() {
        var in = headers("Connection", "keep-alive", "Keep-Alive", "timeout=5", "Transfer-Encoding", "chunked",
                "Upgrade", "websocket", "Accept", "application/json");

        assertThat(ProxyHeaders.requestHeadersToForward(in).keySet()).containsExactly("Accept");
    }

    @Test
    void stripsHeadersNamedInConnectionHeader() {
        var in = headers("Connection", "close, X-Private", "X-Private", "secret", "X-Public", "ok");

        assertThat(ProxyHeaders.requestHeadersToForward(in).keySet()).containsExactly("X-Public");
    }

    @Test
    void stripsHeadersTheHttpClientSetsItself() {
        var in = headers("Host", "gateway:8080", "Content-Length", "5", "Content-Type", "text/plain");

        assertThat(ProxyHeaders.requestHeadersToForward(in).keySet()).containsExactly("Content-Type");
    }

    @Test
    void keepsCustomAndAuthHeaders() {
        var in = headers("Authorization", "Bearer x", "X-API-Key", "k1");

        assertThat(ProxyHeaders.requestHeadersToForward(in)).hasSize(2);
    }

    @Test
    void stripsHopByHopAndContentLengthFromResponse() {
        var in = headers("Transfer-Encoding", "chunked", "Content-Length", "10", "Content-Type", "text/plain",
                "X-Custom", "v");

        assertThat(ProxyHeaders.responseHeadersToForward(in).keySet()).containsExactlyInAnyOrder("Content-Type", "X-Custom");
    }
}
