package com.prabhakar.gateway.ratelimit;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import com.prabhakar.gateway.config.GatewayProperties;

/** Periodically asks the active limiter to forget idle keys. */
@Component
public class RateLimitCleanupTask implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RateLimitCleanupTask.class);

    private final ScheduledExecutorService scheduler;

    public RateLimitCleanupTask(RateLimitManager rateLimits, GatewayProperties properties) {
        // Daemon thread: it must never keep the JVM alive on shutdown.
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rate-limit-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        long intervalMillis = properties.rateLimit().cleanupInterval().toMillis();
        scheduler.scheduleWithFixedDelay(() -> {
            // A scheduled task that throws is silently cancelled forever, so always catch here.
            try {
                int removed = rateLimits.removeIdleKeys();
                if (removed > 0) {
                    log.debug("Removed {} idle rate-limit keys", removed);
                }
            } catch (RuntimeException e) {
                log.warn("Rate limit cleanup failed", e);
            }
        }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
