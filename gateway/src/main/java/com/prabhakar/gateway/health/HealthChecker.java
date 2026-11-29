package com.prabhakar.gateway.health;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Active health check: every {@code interval} it pings every backend.
 *  - HEALTHY   -> UNHEALTHY after K consecutive failed pings
 *  - UNHEALTHY -> HEALTHY   after M consecutive successful pings
 * Requiring several results in a row stops a backend from "flapping" on a single lost ping.
 */
public class HealthChecker {

    private static final Logger log = LoggerFactory.getLogger(HealthChecker.class);

    /** Ping results in a row for one backend. */
    private static final class Streak {
        int successes;
        int failures;
    }

    private final BackendRegistry registry;
    private final HealthProbe probe;
    private final int unhealthyThreshold;
    private final int healthyThreshold;

    // Plain HashMap, no locking: only the single health-check thread touches it (scheduleWithFixedDelay never
    // runs two rounds at the same time). Tests call runOnce() directly from one thread too.
    private final Map<String, Streak> streaks = new HashMap<>();

    private ScheduledExecutorService scheduler;

    public HealthChecker(BackendRegistry registry, HealthProbe probe, int unhealthyThreshold, int healthyThreshold) {
        if (unhealthyThreshold < 1 || healthyThreshold < 1) {
            throw new IllegalArgumentException("thresholds must be >= 1");
        }
        this.registry = registry;
        this.probe = probe;
        this.unhealthyThreshold = unhealthyThreshold;
        this.healthyThreshold = healthyThreshold;
    }

    public void start(long intervalMillis) {
        // Daemon thread: it must never keep the JVM alive on shutdown.
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "health-checker");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            // A scheduled task that throws is silently cancelled forever, so always catch here.
            try {
                runOnce();
            } catch (RuntimeException e) {
                log.warn("Health check round failed", e);
            }
        }, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** One full round: ping all backends in parallel, then update their states. */
    public void runOnce() {
        List<Backend> backends = registry.all();
        Map<Backend, Boolean> results = pingAll(backends);

        for (Backend backend : backends) {
            apply(backend, results.getOrDefault(backend, false));
        }
        // Forget streaks of backends that were removed, so the map cannot grow forever.
        streaks.keySet().removeIf(id -> backends.stream().noneMatch(b -> b.id().equals(id)));
    }

    private Map<Backend, Boolean> pingAll(List<Backend> backends) {
        Map<Backend, Boolean> results = new HashMap<>();
        // One virtual thread per ping: a dead backend that takes the full timeout does not delay the others.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Map<Backend, Future<Boolean>> futures = new HashMap<>();
            List<Backend> order = new ArrayList<>(backends);
            for (Backend backend : order) {
                futures.put(backend, executor.submit(() -> probe.isHealthy(backend)));
            }
            for (Backend backend : order) {
                try {
                    results.put(backend, futures.get(backend).get());
                } catch (ExecutionException e) {
                    results.put(backend, false);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results.put(backend, false);
                }
            }
        }
        return results;
    }

    private void apply(Backend backend, boolean pingOk) {
        Streak streak = streaks.computeIfAbsent(backend.id(), id -> new Streak());
        if (pingOk) {
            streak.successes++;
            streak.failures = 0;
            if (backend.state() == HealthState.UNHEALTHY && streak.successes >= healthyThreshold) {
                backend.setState(HealthState.HEALTHY);
                // Fresh evidence the backend works beats an old passive ejection.
                backend.clearEjection();
                log.info("{} ({}) is HEALTHY again", backend.id(), backend.url());
            }
        } else {
            streak.failures++;
            streak.successes = 0;
            if (backend.state() == HealthState.HEALTHY && streak.failures >= unhealthyThreshold) {
                backend.setState(HealthState.UNHEALTHY);
                log.warn("{} ({}) is UNHEALTHY after {} failed health checks", backend.id(), backend.url(),
                        streak.failures);
            }
        }
    }
}
