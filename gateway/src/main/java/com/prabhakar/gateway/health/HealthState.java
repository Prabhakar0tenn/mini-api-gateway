package com.prabhakar.gateway.health;

/** Whether the gateway currently considers a backend usable. Driven by health checks (step 4). */
public enum HealthState {
    HEALTHY,
    UNHEALTHY
}
