package com.prabhakar.gateway.admin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.prabhakar.gateway.config.GatewayProperties;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Guards /admin/** with a static key in the X-Admin-Key header (from configuration).
 * Simple on purpose: enough to keep strangers out, but a real deployment would also restrict the network
 * (security group / private interface) and use TLS, because a static key sent over plain HTTP can be sniffed.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class AdminKeyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminKeyFilter.class);

    private final byte[] expectedKey;
    private final Set<String> allowedIps;

    public AdminKeyFilter(GatewayProperties properties) {
        String key = properties.admin().apiKey();
        this.expectedKey = key == null ? new byte[0] : key.getBytes(StandardCharsets.UTF_8);
        this.allowedIps = Set.copyOf(properties.admin().allowedIps());
        if (expectedKey.length == 0) {
            log.warn("gateway.admin.api-key is empty: the admin API is DISABLED");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/admin");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (expectedKey.length == 0) {
            reject(response, 403, "Admin API is disabled (no gateway.admin.api-key configured)");
            return;
        }
        // Optional network restriction. getRemoteAddr() is the TCP peer, not a header, so it cannot be spoofed.
        if (!allowedIps.isEmpty() && !allowedIps.contains(request.getRemoteAddr())) {
            reject(response, 403, "Admin API is not available from this address");
            return;
        }
        String provided = request.getHeader("X-Admin-Key");
        // MessageDigest.isEqual compares in constant time, so response timing cannot be used to guess the key
        // character by character (a plain String.equals stops at the first difference).
        if (provided == null || !MessageDigest.isEqual(provided.getBytes(StandardCharsets.UTF_8), expectedKey)) {
            reject(response, 401, "Missing or invalid X-Admin-Key");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        String body = "{\"status\":" + status + ",\"error\":\"" + message + "\"}";
        response.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    }
}
