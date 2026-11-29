package com.prabhakar.gateway.ratelimit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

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
 * Runs BEFORE the proxy controller: a rejected request costs almost nothing because we never
 * pick a backend, open a connection or read the body.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimitManager rateLimits;
    private final boolean enabled;

    public RateLimitFilter(RateLimitManager rateLimits, GatewayProperties properties) {
        this.rateLimits = rateLimits;
        this.enabled = properties.rateLimit().enabled();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Only proxied traffic is limited; admin and other endpoints are not.
        return !enabled || !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        RateLimitResult result = rateLimits.current().tryAcquire(clientKey(request));

        response.setHeader("X-RateLimit-Limit", String.valueOf(result.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remaining()));

        if (result.allowed()) {
            chain.doFilter(request, response);
            return;
        }

        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
        response.setContentType("application/json");
        String body = "{\"status\":429,\"error\":\"Rate limit exceeded\",\"retryAfterSeconds\":"
                + result.retryAfterSeconds() + "}";
        response.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Identify the caller: the API key if sent, otherwise the IP address.
     * The prefix keeps the two namespaces apart (an API key that equals someone's IP must not share a bucket).
     */
    static String clientKey(HttpServletRequest request) {
        String apiKey = request.getHeader("X-API-Key");
        if (apiKey != null && !apiKey.isBlank()) {
            return "key:" + apiKey;
        }
        return "ip:" + request.getRemoteAddr();
    }
}
