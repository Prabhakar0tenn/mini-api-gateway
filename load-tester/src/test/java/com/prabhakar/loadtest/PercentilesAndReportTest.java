package com.prabhakar.loadtest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PercentilesAndReportTest {

    private static long[] oneToHundredMillis() {
        long[] values = new long[100];
        for (int i = 0; i < 100; i++) {
            values[i] = (i + 1) * 1_000_000L; // 1 ms ... 100 ms
        }
        return values;
    }

    @Test
    void nearestRankPercentiles() {
        long[] sorted = oneToHundredMillis();

        assertEquals(50_000_000L, Percentiles.nearestRank(sorted, 50));
        assertEquals(95_000_000L, Percentiles.nearestRank(sorted, 95));
        assertEquals(99_000_000L, Percentiles.nearestRank(sorted, 99));
        assertEquals(100_000_000L, Percentiles.nearestRank(sorted, 100));
    }

    @Test
    void percentileOfSmallAndEmptyArrays() {
        assertEquals(0, Percentiles.nearestRank(new long[0], 99));
        assertEquals(7, Percentiles.nearestRank(new long[] {7}, 1));
        assertEquals(7, Percentiles.nearestRank(new long[] {7}, 99));
        assertEquals(1, Percentiles.nearestRank(new long[] {1, 2, 3, 4}, 0)); // never below the first element
    }

    @Test
    void resultMathTreats429AsPolicyNotError() {
        LoadTestResult r = new LoadTestResult(2.0, 80, 10, 1, 4, 5, new long[0]);

        assertEquals(100, r.total());
        assertEquals(9, r.errors()); // 4 x 5xx + 5 x no response; the 429s are not errors
        assertEquals(50.0, r.requestsPerSecond(), 0.0001);
    }

    @Test
    void reportContainsEveryRequiredNumber() {
        LoadTestConfig config = LoadTestConfig.parse(new String[] {"http://localhost:8080/api/hello", "10", "5s"});
        LoadTestResult r = new LoadTestResult(5.0, 400, 50, 0, 3, 2, oneToHundredMillis());

        String report = ReportFormatter.format(config, r);

        assertTrue(report.contains("Total requests") && report.contains("455"), report);
        assertTrue(report.contains("Requests/sec") && report.contains("91.0"), report);
        assertTrue(report.contains("Rate limited (429)") && report.contains("50"), report);
        assertTrue(report.contains("Errors (5xx + no response)") && report.contains("5"), report);
        assertTrue(report.contains("p50") && report.contains("50.00 ms"), report);
        assertTrue(report.contains("p95") && report.contains("95.00 ms"), report);
        assertTrue(report.contains("p99") && report.contains("99.00 ms"), report);
    }
}
