# Design diagrams (Mermaid)

GitHub and VS Code (Markdown Preview Mermaid) render these. Updated at every step. The status table says which parts exist yet.

| Component | Step | Status |
| --- | --- | --- |
| Proxy core, Round Robin, BackendRegistry, demo backend | 1 | done |
| Rate limiter + filter | 2 | done |
| Weighted RR, Least Connections, Consistent Hash | 3 | planned |
| Health checks (active + passive) | 4 | planned |
| Circuit breaker + retry | 5 | planned |
| Metrics + admin API | 6 | planned |
| Load tester | 7 | planned |
| Sliding window limiter | 8 | planned |

---

## 1. Architecture (the target system, what runs where)

```mermaid
flowchart LR
    Client([Client / Load tester]) -->|HTTP :8080| GW

    subgraph GW[Gateway JVM  -Xmx128m  Spring MVC + virtual threads]
        direction TB
        RL[RateLimitFilter<br/>step 2, 8]
        PC[ProxyController<br/>/api/**]
        PS[ProxyService]
        LB[LoadBalancerManager<br/>RR / WRR / LeastConn / ConsistentHash]
        CB[CircuitBreaker per backend<br/>step 5]
        RP[RetryPolicy<br/>step 5]
        REG[(BackendRegistry<br/>in memory)]
        HC[HealthChecker<br/>scheduled, step 4]
        MET[MetricsRegistry<br/>step 6]
        ADM[AdminController<br/>/admin/**, step 6]
        RL --> PC --> PS
        PS --> LB --> REG
        PS --> CB
        PS --> RP
        PS --> MET
        HC --> REG
        ADM --> REG
        ADM --> LB
        ADM --> MET
        ADM --> RL
    end

    PS -->|java.net.http.HttpClient| B1[Backend :8081]
    PS --> B2[Backend :8082]
    PS --> B3[Backend :8083]
    HC -. GET /health .-> B1
    HC -. GET /health .-> B2
    HC -. GET /health .-> B3
    Operator([Operator + X-Admin-Key]) --> ADM
```

## 2. HLD — layers and responsibilities

```mermaid
flowchart TB
    subgraph Edge[Edge layer - cross-cutting checks]
        F1[RateLimitFilter<br/>429 before any work is done]
        F2[AdminKeyFilter<br/>401 for /admin without key]
    end
    subgraph Routing[Routing layer]
        C1[ProxyController]
        S1[ProxyService]
        L1[LoadBalancer strategies]
    end
    subgraph Resilience[Resilience layer]
        R1[CircuitBreaker]
        R2[RetryPolicy]
        R3[Health checks active+passive]
    end
    subgraph State[In-memory state]
        ST1[BackendRegistry]
        ST2[Rate limit buckets<br/>ConcurrentHashMap]
        ST3[Metrics: LongAdder histogram]
    end
    Edge --> Routing --> Resilience
    Routing --> State
    Resilience --> State
    Edge --> State
```

Why this layering: edge checks are cheapest and run first (reject early); routing decides *where*; resilience decides *whether it is safe* and *what to do on failure*; state is shared by all request threads and is lock-free on the hot path.

## 3. LLD — class diagram (step 1 classes that exist today)

```mermaid
classDiagram
    class GatewayProperties {
        <<record>>
        Proxy proxy
        LoadBalancing loadBalancing
        List~BackendEntry~ backends
    }
    class ProxyController {
        +proxy(HttpServletRequest) ResponseEntity
    }
    class ProxyService {
        +forward(ProxyRequest) ProxyResponse
    }
    class ProxyHeaders {
        <<utility>>
        +requestHeadersToForward(Map)
        +responseHeadersToForward(Map)
    }
    class ProxyException {
        int status
    }
    class ProxyExceptionHandler
    class LoadBalancer {
        <<interface>>
        +choose(RequestContext) Optional~Backend~
    }
    class RoundRobinLoadBalancer {
        -AtomicInteger counter
    }
    class LoadBalancerManager {
        -volatile active
        +current() LoadBalancer
        +switchTo(algorithm)
    }
    class RequestContext {
        <<record>>
        clientIp, apiKey, method, path
        excludedBackendIds
        +clientKey() String
    }
    class BackendRegistry {
        -volatile List~Backend~ backends
        +add(url, weight) Backend
        +remove(id) boolean
        +eligible(ctx) List~Backend~
    }
    class Backend {
        id, url, weight
        AtomicInteger activeConnections
        LongAdder totalRequests
        volatile HealthState state
        +isAvailable() boolean
    }
    class HealthState {
        <<enum>>
        HEALTHY
        UNHEALTHY
    }

    ProxyController --> ProxyService
    ProxyService --> LoadBalancerManager
    ProxyService --> ProxyHeaders
    ProxyService ..> ProxyException : throws
    ProxyExceptionHandler ..> ProxyException : handles
    LoadBalancerManager o-- LoadBalancer
    LoadBalancer <|.. RoundRobinLoadBalancer
    RoundRobinLoadBalancer --> BackendRegistry
    BackendRegistry o-- Backend
    Backend --> HealthState
    LoadBalancer ..> RequestContext
```

## 3b. LLD — rate limiting (step 2)

```mermaid
classDiagram
    class RateLimitFilter {
        <<OncePerRequestFilter>>
        -clientKey(request) String
        #doFilterInternal()
    }
    class RateLimitManager {
        -volatile Active active
        +current() RateLimiter
        +reconfigure(RateLimitSettings)
        +removeIdleKeys() int
    }
    class RateLimiter {
        <<interface>>
        +tryAcquire(key) RateLimitResult
        +removeIdleKeys() int
        +trackedKeys() int
    }
    class TokenBucketRateLimiter {
        -ConcurrentHashMap buckets  key to AtomicReference of BucketState
        -capacity
        -refillPerSecond
    }
    class BucketState {
        <<record>>
        double tokens
        long lastRefillNanos
    }
    class RateLimitResult {
        <<record>>
        allowed, limit, remaining, retryAfterSeconds
    }
    class RateLimitSettings {
        <<record>>
        algorithm, capacity, refillPerSecond
    }
    class RateLimitCleanupTask {
        -ScheduledExecutorService scheduler
    }
    class TimeSource {
        <<interface>>
        +nanoTime() long
        +currentTimeMillis() long
    }
    RateLimitFilter --> RateLimitManager
    RateLimitManager --> RateLimiter
    RateLimiter <|.. TokenBucketRateLimiter
    TokenBucketRateLimiter --> BucketState
    TokenBucketRateLimiter --> TimeSource
    TokenBucketRateLimiter ..> RateLimitResult
    RateLimitManager --> RateLimitSettings
    RateLimitCleanupTask --> RateLimitManager
    TimeSource <|.. SystemTimeSource
```

### Token bucket: what one `tryAcquire` does (CAS loop)

```mermaid
flowchart TD
    A([tryAcquire key]) --> B[get or create bucket<br/>computeIfAbsent, starts full]
    B --> C[read current state<br/>tokens, lastRefill]
    C --> D[now = nanoTime<br/>tokens' = min capacity, tokens + elapsed x refillRate]
    D --> E{tokens' >= 1 ?}
    E -- no --> R([REJECT: 429<br/>retryAfter = ceil 1 - tokens' / rate])
    E -- yes --> F[new state = tokens' - 1, now]
    F --> G{compareAndSet<br/>current -> new}
    G -- success --> OK([ALLOW<br/>remaining = floor tokens])
    G -- another thread won --> C
```

## 4. Request flow (steps 1 and 2)

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant RF as RateLimitFilter
    participant RL as RateLimiter (token bucket)
    participant PC as ProxyController
    participant PS as ProxyService
    participant LB as LoadBalancer (RR)
    participant REG as BackendRegistry
    participant B as Backend (8081..8083)

    C->>RF: GET /api/hello  (X-API-Key optional)
    RF->>RL: tryAcquire("key:abc" or "ip:1.2.3.4")
    alt bucket empty
        RL-->>RF: rejected
        RF-->>C: 429 + Retry-After + X-RateLimit-*  (no backend touched)
    else allowed
        RL-->>RF: allowed (remaining)
        RF->>PC: continue filter chain
    end
    PC->>PC: build ProxyRequest (raw path, headers, body<=1MB, requestId)
    PC->>PS: forward(request)
    PS->>LB: choose(ctx)
    LB->>REG: eligible(ctx)
    REG-->>LB: healthy, not excluded backends
    alt none available
        LB-->>PS: empty
        PS-->>C: 503 JSON error
    else one chosen
        LB-->>PS: backend
        PS->>PS: activeConnections++
        PS->>B: HttpClient.send (X-Forwarded-For, X-Request-Id)
        alt timeout
            PS-->>C: 504
        else IO error
            PS-->>C: 502
        else response
            B-->>PS: status, headers, body
            PS-->>PC: ProxyResponse
            PC-->>C: same status/body + X-Request-Id + X-Backend-Id
        end
        PS->>PS: finally activeConnections--
    end
```
