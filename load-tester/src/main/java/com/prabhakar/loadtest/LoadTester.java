package com.prabhakar.loadtest;

/**
 * Entry point: java -jar load-tester.jar {@code <url> <concurrency> <duration> [api-key]}
 * No framework, just a main method.
 */
public final class LoadTester {

    private LoadTester() {
    }

    public static void main(String[] args) throws Exception {
        LoadTestConfig config;
        try {
            config = LoadTestConfig.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println();
            System.err.println(LoadTestConfig.USAGE);
            System.exit(2);
            return;
        }

        System.out.printf("Running %d clients against %s for %s ...%n",
                config.concurrency(), config.target(), config.duration());
        LoadTestResult result = new LoadTestRunner().run(config);
        System.out.print(ReportFormatter.format(config, result));
    }
}
