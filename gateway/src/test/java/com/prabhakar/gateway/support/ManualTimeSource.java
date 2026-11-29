package com.prabhakar.gateway.support;

import java.util.concurrent.atomic.AtomicLong;

import com.prabhakar.gateway.common.TimeSource;

/** A clock that only moves when the test says so. Thread-safe so concurrency tests can share it. */
public class ManualTimeSource implements TimeSource {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

    @Override
    public long nanoTime() {
        return nanos.get();
    }

    @Override
    public long currentTimeMillis() {
        return nanos.get() / 1_000_000L;
    }

    public void advanceMillis(long millis) {
        nanos.addAndGet(millis * 1_000_000L);
    }

    public void advanceSeconds(long seconds) {
        advanceMillis(seconds * 1000L);
    }
}
