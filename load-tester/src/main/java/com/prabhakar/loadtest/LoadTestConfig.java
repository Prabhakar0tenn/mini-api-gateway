package com.prabhakar.loadtest;

import java.net.URI;
import java.time.Duration;

/**
 * What to test. Command line: {@code <url> <concurrency> <duration> [api-key]}
 * duration examples: 30 (seconds), 30s, 2m.
 */
public record LoadTestConfig(URI target, int concurrency, Duration duration, String apiKey) {

    public static final String USAGE = """
            Usage: java -jar load-tester.jar <url> <concurrency> <duration> [api-key]
              url          full URL to call with GET, e.g. http://localhost:8080/api/hello
              concurrency  number of parallel clients (virtual threads), e.g. 50
              duration     how long to run: 30 (seconds), 30s or 2m
              api-key      optional, sent as the X-API-Key header
            Example: java -jar load-tester.jar http://localhost:8080/api/hello 50 30s my-key""";

    public LoadTestConfig {
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be >= 1");
        }
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException("duration must be positive");
        }
    }

    /** @throws IllegalArgumentException with a human-readable message when the arguments are wrong */
    public static LoadTestConfig parse(String[] args) {
        if (args.length < 3 || args.length > 4) {
            throw new IllegalArgumentException("expected 3 or 4 arguments but got " + args.length);
        }
        URI target = URI.create(args[0]);
        if (target.getScheme() == null || target.getHost() == null
                || !(target.getScheme().equals("http") || target.getScheme().equals("https"))) {
            throw new IllegalArgumentException("url must look like http://host:port/path");
        }
        int concurrency = parseInt(args[1], "concurrency");
        Duration duration = parseDuration(args[2]);
        String apiKey = args.length == 4 ? args[3] : null;
        return new LoadTestConfig(target, concurrency, duration, apiKey);
    }

    private static int parseInt(String text, String name) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number, got: " + text);
        }
    }

    static Duration parseDuration(String text) {
        try {
            if (text.endsWith("m")) {
                return Duration.ofMinutes(Long.parseLong(text.substring(0, text.length() - 1)));
            }
            if (text.endsWith("s")) {
                return Duration.ofSeconds(Long.parseLong(text.substring(0, text.length() - 1)));
            }
            return Duration.ofSeconds(Long.parseLong(text));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("duration must look like 30, 30s or 2m, got: " + text);
        }
    }
}
