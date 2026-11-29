package com.prabhakar.loadtest;

/** Percentile calculation on an already sorted array. */
final class Percentiles {

    private Percentiles() {
    }

    /**
     * Nearest-rank percentile: the value at position ceil(p/100 * n) (1-based) of the sorted data.
     * Example: for 100 sorted values, p99 is the 99th value, so 1% of requests were slower than it.
     * Returns 0 for an empty array.
     */
    static long nearestRank(long[] sortedValues, double percentile) {
        if (sortedValues.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(percentile / 100.0 * sortedValues.length);
        int index = Math.min(Math.max(rank, 1), sortedValues.length) - 1;
        return sortedValues[index];
    }
}
