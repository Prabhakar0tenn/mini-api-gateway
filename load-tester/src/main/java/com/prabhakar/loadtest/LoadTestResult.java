package com.prabhakar.loadtest;

/**
 * Outcome of a finished run.
 *
 * @param success        responses with a 2xx status
 * @param rateLimited    responses with status 429 (the gateway's rate limiter said no)
 * @param otherClientErr other 4xx responses
 * @param serverErrors   5xx responses
 * @param networkErrors  no response at all: connection refused/reset, timeout
 * @param successLatenciesNanosSorted latency of every 2xx response, ascending
 */
public record LoadTestResult(double elapsedSeconds, long success, long rateLimited, long otherClientErr,
                             long serverErrors, long networkErrors, long[] successLatenciesNanosSorted) {

    public long total() {
        return success + rateLimited + otherClientErr + serverErrors + networkErrors;
    }

    /** Failed requests in the sense of "something broke": 5xx and no-response. 429 is NOT an error, it is policy. */
    public long errors() {
        return serverErrors + networkErrors;
    }

    public double requestsPerSecond() {
        return elapsedSeconds <= 0 ? 0 : total() / elapsedSeconds;
    }
}
