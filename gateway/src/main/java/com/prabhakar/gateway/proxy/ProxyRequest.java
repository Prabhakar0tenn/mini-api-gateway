package com.prabhakar.gateway.proxy;

import java.util.List;
import java.util.Map;

/**
 * A client request, already read off the servlet API, ready to be forwarded.
 * Using our own small record keeps ProxyService free of servlet classes, which makes it easy to unit test.
 *
 * @param pathAndQuery raw path plus raw query string, e.g. "/api/hello?name=a%20b" (NOT decoded, so it is forwarded as-is)
 */
public record ProxyRequest(String method, String pathAndQuery, Map<String, List<String>> headers,
                           byte[] body, String clientIp, String apiKey, String requestId) {
}
