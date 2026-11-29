package com.prabhakar.demobackend;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Fake business backend. Lets us simulate a healthy, slow or flaky service so we can
 * exercise the gateway's load balancer, health checks and circuit breaker.
 */
@RestController
public class DemoController {

    private final int port;
    private final String backendId;

    public DemoController(@Value("${server.port}") int port) {
        this.port = port;
        this.backendId = "backend-" + port;
    }

    /** Used by the gateway's active health check (step 4). */
    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }

    /** Tells the caller WHICH instance answered. Handy to see load balancing in action. */
    @GetMapping("/api/hello")
    public Map<String, Object> hello() {
        return Map.of("message", "hello", "backendId", backendId, "port", port);
    }

    /** Sleeps for {@code ms} milliseconds. Used to trigger gateway timeouts / test least-connections. */
    @GetMapping("/api/slow")
    public Map<String, Object> slow(@RequestParam(defaultValue = "500") long ms) throws InterruptedException {
        // Cap the sleep so a typo cannot hang a server thread for hours.
        Thread.sleep(Math.min(Math.max(ms, 0), 60_000));
        return Map.of("backendId", backendId, "sleptMs", ms);
    }

    /** Fails with HTTP 500 for roughly {@code rate} (0.0 to 1.0) of the calls. Used for circuit breaker demos. */
    @GetMapping("/api/fail")
    public ResponseEntity<Map<String, Object>> fail(@RequestParam(defaultValue = "0.5") double rate) {
        // ThreadLocalRandom: no shared lock between request threads.
        boolean shouldFail = ThreadLocalRandom.current().nextDouble() < rate;
        if (shouldFail) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("backendId", backendId, "error", "simulated failure"));
        }
        return ResponseEntity.ok(Map.of("backendId", backendId, "result", "ok"));
    }

    /** Echoes the request body back; proves the gateway preserves method + body. */
    @PostMapping("/api/echo")
    public Map<String, Object> echo(@RequestBody(required = false) String body) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("backendId", backendId);
        response.put("received", body == null ? "" : body);
        return response;
    }
}
