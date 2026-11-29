package com.prabhakar.gateway.proxy;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Decides which headers may be copied between client, gateway and backend.
 *
 * "Hop-by-hop" headers (RFC 9110 / 7230) only make sense for ONE network connection,
 * so a proxy must not forward them. We also drop headers the JDK HttpClient refuses to set itself.
 */
final class ProxyHeaders {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade");

    // JDK HttpClient throws if we set these ("restricted headers"): it computes them from the request itself.
    private static final Set<String> SET_BY_HTTP_CLIENT = Set.of("host", "content-length", "expect");

    private ProxyHeaders() {
    }

    /** Request headers to send to the backend (case-insensitive map, original values kept). */
    static Map<String, List<String>> requestHeadersToForward(Map<String, List<String>> incoming) {
        Set<String> dropped = namesListedInConnectionHeader(incoming);
        Map<String, List<String>> result = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        incoming.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && !SET_BY_HTTP_CLIENT.contains(lower) && !dropped.contains(lower)) {
                result.put(name, values);
            }
        });
        return result;
    }

    /** Response headers to send back to the client. */
    static Map<String, List<String>> responseHeadersToForward(Map<String, List<String>> fromBackend) {
        Set<String> dropped = namesListedInConnectionHeader(fromBackend);
        Map<String, List<String>> result = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        fromBackend.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            // content-length is recomputed by our own servlet container from the body we write.
            if (!HOP_BY_HOP.contains(lower) && !lower.equals("content-length") && !dropped.contains(lower)) {
                result.put(name, values);
            }
        });
        return result;
    }

    /** "Connection: close, X-Custom" means X-Custom is also hop-by-hop for this connection. */
    private static Set<String> namesListedInConnectionHeader(Map<String, List<String>> headers) {
        Set<String> names = new HashSet<>();
        headers.forEach((name, values) -> {
            if (name.equalsIgnoreCase("connection")) {
                for (String value : values) {
                    for (String token : value.split(",")) {
                        String trimmed = token.trim().toLowerCase(Locale.ROOT);
                        if (!trimmed.isEmpty()) {
                            names.add(trimmed);
                        }
                    }
                }
            }
        });
        return names;
    }
}
