package com.prabhakar.gateway.proxy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.prabhakar.gateway.config.GatewayProperties;

import jakarta.servlet.http.HttpServletRequest;

/** Entry point for everything under /api/**. Translates servlet objects to and from our own records. */
@RestController
public class ProxyController {

    /** Request attribute used so the error handler can put the request id in error bodies. */
    public static final String REQUEST_ID_ATTRIBUTE = "gateway.requestId";

    // Only accept a client-supplied request id if it is short and harmless (it ends up in logs and headers).
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final ProxyService proxyService;
    private final long maxBodyBytes;

    public ProxyController(ProxyService proxyService, GatewayProperties properties) {
        this.proxyService = proxyService;
        this.maxBodyBytes = properties.proxy().maxRequestBody().toBytes();
    }

    // No "method = ..." on purpose: any HTTP verb (GET, POST, PUT, DELETE, PATCH...) is proxied.
    @RequestMapping("/api/**")
    public ResponseEntity<byte[]> proxy(HttpServletRequest servletRequest) throws IOException {
        String requestId = resolveRequestId(servletRequest.getHeader("X-Request-Id"));
        servletRequest.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);

        ProxyRequest request = new ProxyRequest(
                servletRequest.getMethod(),
                rawPathAndQuery(servletRequest),
                readHeaders(servletRequest),
                readBody(servletRequest),
                servletRequest.getRemoteAddr(),
                servletRequest.getHeader("X-API-Key"),
                requestId);

        ProxyResponse response = proxyService.forward(request);

        HttpHeaders headers = new HttpHeaders();
        response.headers().forEach(headers::addAll);
        headers.set("X-Request-Id", requestId);
        headers.set("X-Backend-Id", response.backendId());
        headers.set("X-Gateway-Attempts", String.valueOf(response.attempts()));
        return ResponseEntity.status(response.status()).headers(headers).body(response.body());
    }

    private byte[] readBody(HttpServletRequest request) throws IOException {
        // Read one byte more than allowed so we can tell "exactly at the limit" from "too big".
        byte[] body = request.getInputStream().readNBytes((int) maxBodyBytes + 1);
        if (body.length > maxBodyBytes) {
            throw new ProxyException(413, "Request body larger than " + maxBodyBytes + " bytes");
        }
        return body;
    }

    private static String rawPathAndQuery(HttpServletRequest request) {
        // getRequestURI() is NOT decoded, so %20 and friends reach the backend exactly as the client sent them.
        String query = request.getQueryString();
        return query == null ? request.getRequestURI() : request.getRequestURI() + "?" + query;
    }

    private static Map<String, List<String>> readHeaders(HttpServletRequest request) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, new ArrayList<>(Collections.list(request.getHeaders(name))));
        }
        return headers;
    }

    private static String resolveRequestId(String incoming) {
        if (incoming != null && SAFE_REQUEST_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }
}
