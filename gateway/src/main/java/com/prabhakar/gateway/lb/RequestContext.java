package com.prabhakar.gateway.lb;

import java.util.Set;

/**
 * Everything a load balancer may need to know about one incoming request.
 * A record keeps it immutable, so it is safe to pass between threads.
 *
 * @param clientIp           remote address of the caller (used by consistent hashing)
 * @param apiKey             value of X-API-Key, or null if the header is absent
 * @param method             HTTP method
 * @param path               request path
 * @param excludedBackendIds backends this request already tried (so a retry can pick a different one)
 */
public record RequestContext(String clientIp, String apiKey, String method, String path,
                             Set<String> excludedBackendIds) {

    public RequestContext {
        excludedBackendIds = excludedBackendIds == null ? Set.of() : Set.copyOf(excludedBackendIds);
    }

    public static RequestContext of(String clientIp, String apiKey, String method, String path) {
        return new RequestContext(clientIp, apiKey, method, path, Set.of());
    }

    /** Key used for consistent hashing and rate limiting: the API key if present, else the client IP. */
    public String clientKey() {
        return apiKey != null && !apiKey.isBlank() ? apiKey : clientIp;
    }
}
