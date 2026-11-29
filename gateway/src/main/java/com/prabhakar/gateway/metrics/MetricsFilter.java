package com.prabhakar.gateway.metrics;

import java.io.IOException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.prabhakar.gateway.common.TimeSource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Measures every /api request: how long it took and which status it ended with.
 * It runs BEFORE the rate limit filter (lower order number = earlier), so 429 rejections are counted too.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class MetricsFilter extends OncePerRequestFilter {

    private final MetricsRegistry metrics;
    private final TimeSource time;

    public MetricsFilter(MetricsRegistry metrics, TimeSource time) {
        this.metrics = metrics;
        this.time = time;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = time.nanoTime();
        int status = 500; // what we report if the chain throws before a status was set
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            metrics.recordRequest(status, time.nanoTime() - start);
        }
    }
}
