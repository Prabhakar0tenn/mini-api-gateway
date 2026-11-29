package com.prabhakar.gateway.health;

import com.prabhakar.gateway.lb.RequestContext;

/** Tiny helper so tests do not repeat the same RequestContext arguments. */
final class RequestContextFixture {

    private RequestContextFixture() {
    }

    static RequestContext any() {
        return RequestContext.of("1.2.3.4", null, "GET", "/api/x");
    }
}
