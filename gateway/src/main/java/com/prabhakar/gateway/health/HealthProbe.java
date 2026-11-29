package com.prabhakar.gateway.health;

/** Answers one question: "is this backend answering health pings right now?" An interface so tests can fake it. */
public interface HealthProbe {

    boolean isHealthy(Backend backend);
}
