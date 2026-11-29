package com.prabhakar.gateway.metrics;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Counts events per second for the last N seconds, to answer "how many requests per second recently?".
 *
 * N slots, one per second: slot = epochSecond % N. Each slot remembers WHICH second it currently holds.
 * When a new second starts and reuses a slot, the first writer resets it. No background thread, no lock.
 */
class RecentRate {

    private final int windowSeconds;
    private final AtomicLongArray slotSecond; // which epoch second each slot holds
    private final AtomicLongArray slotCount;  // events counted in that second

    RecentRate(int windowSeconds) {
        this.windowSeconds = windowSeconds;
        this.slotSecond = new AtomicLongArray(windowSeconds);
        this.slotCount = new AtomicLongArray(windowSeconds);
    }

    void record(long epochSecond) {
        int slot = (int) (epochSecond % windowSeconds);
        long holding = slotSecond.get(slot);
        if (holding != epochSecond && slotSecond.compareAndSet(slot, holding, epochSecond)) {
            // Exactly one thread wins the CAS and clears the slot for the new second. An increment from another
            // thread landing between the CAS and this reset can be lost: a tiny error that is fine for a rate gauge.
            slotCount.set(slot, 0);
        }
        slotCount.incrementAndGet(slot);
    }

    /** Average events per second over the window, counting only slots that still belong to the window. */
    double perSecond(long nowEpochSecond) {
        long total = 0;
        for (int i = 0; i < windowSeconds; i++) {
            long second = slotSecond.get(i);
            if (nowEpochSecond - second < windowSeconds && second <= nowEpochSecond) {
                total += slotCount.get(i);
            }
        }
        return total / (double) windowSeconds;
    }
}
