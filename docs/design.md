# Design diagrams (Mermaid)

GitHub and VS Code (Markdown Preview Mermaid) render these. Updated at every step; all nine steps are done.
New to the project? Read [architecture-overview.md](architecture-overview.md) first (one-page HLD, LLD, flows, thread map).

| Component | Step | Status |
| --- | --- | --- |
| Proxy core, Round Robin, BackendRegistry, demo backend | 1 | done |
| Rate limiter + filter | 2 | done |
| Weighted RR, Least Connections, Consistent Hash | 3 | done |
| Health checks (active + passive) | 4 | done |
| Circuit breaker + retry | 5 | done |
| Metrics + admin API | 6 | done |
| Load tester | 7 | done |
| Sliding window limiter | 8 | done |
| README, deployment notes (systemd, -Xmx128m) | 9 | done |

---

## 1. Architecture (what runs where)

```mermaid
flowchart LR
    Client([Client / Load tester]) -->|HTTP :8080| GW

    subgraph GW[Gateway JVM  -Xmx128m  Spring MVC + virtual threads]
        direction TB
        RL[RateLimitFilter<br/>token bucket or sliding window]
        PC[ProxyController<br/>/api/**]
        PS[ProxyService]
        LB[LoadBalancerManager<br/>RR / WRR / LeastConn / ConsistentHash]
        CB[CircuitBreaker per backend]
        RP[RetryPolicy<br/>idempotent only, backoff + jitter]
        REG[(BackendRegistry<br/>in memory)]
        HC[HealthChecker<br/>scheduled pings]
        MET[MetricsRegistry<br/>histogram + counters]
        ADM[AdminController<br/>/admin/**]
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

## 3. LLD — class diagram: proxy core and registry (step 1)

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

## 3c. LLD — load balancing strategies (step 3)

```mermaid
classDiagram
    class LoadBalancer {
        <<interface>>
        +choose(RequestContext) Optional~Backend~
    }
    class RoundRobinLoadBalancer {
        -AtomicInteger counter
    }
    class WeightedRoundRobinLoadBalancer {
        -Map currentWeights
        -Object lock
    }
    class LeastConnectionsLoadBalancer {
        -AtomicInteger tieBreaker
    }
    class ConsistentHashLoadBalancer {
        -volatile Ring ring
        -int virtualNodes
        +hash(String) long
    }
    class Ring {
        <<record>>
        List source
        NavigableMap points
    }
    class LoadBalancerManager {
        -Map strategies
        -volatile active
    }
    class BackendRegistry
    LoadBalancer <|.. RoundRobinLoadBalancer
    LoadBalancer <|.. WeightedRoundRobinLoadBalancer
    LoadBalancer <|.. LeastConnectionsLoadBalancer
    LoadBalancer <|.. ConsistentHashLoadBalancer
    ConsistentHashLoadBalancer --> Ring
    LoadBalancerManager o-- LoadBalancer
    RoundRobinLoadBalancer --> BackendRegistry
    WeightedRoundRobinLoadBalancer --> BackendRegistry
    LeastConnectionsLoadBalancer --> BackendRegistry
    ConsistentHashLoadBalancer --> BackendRegistry
```

### Consistent hash ring (3 backends, virtual nodes shown as small letters)

```mermaid
flowchart LR
    subgraph Ring[Hash ring, sorted by TreeMap, clockwise]
        direction LR
        a1((A#0)) --> b1((B#0)) --> c1((C#0)) --> a2((A#1)) --> c2((C#1)) --> b2((B#1)) --> a3((A#2)) --> a1
    end
    K([key hash lands here]) -.->|ceilingEntry: first point clockwise| c2
    c2 -->|backend C unhealthy?<br/>keep walking clockwise| b2
```

### Smooth weighted round robin (weights A=5, B=1, C=1)

```mermaid
flowchart TD
    S([pick]) --> P1[current += weight for every backend]
    P1 --> P2[choose backend with highest current]
    P2 --> P3[chosen.current -= total weight]
    P3 --> E([return chosen])
```

Sequence for 7 picks: A A B A C A A. Each cycle of 7 picks gives exactly 5:1:1.

## 3d. LLD — health checks (step 4)

```mermaid
classDiagram
    class Backend {
        id, url, weight
        AtomicInteger activeConnections
        AtomicInteger consecutiveFailures
        LongAdder totalRequests
        LongAdder totalFailures
        volatile HealthState state
        volatile long ejectedUntilNanos
        +isAvailable() boolean
        +eject(Duration)
        +clearEjection()
        +isEjected() boolean
    }
    class BackendRegistry {
        -volatile List~Backend~ backends
        +add(url, weight) Backend
        +remove(id) boolean
        +all() List
        +eligible(ctx) List
    }
    class HealthChecker {
        -Map streaks
        -ScheduledExecutorService scheduler
        +runOnce()
        +start(intervalMillis)
    }
    class HealthProbe {
        <<interface>>
        +isHealthy(Backend) boolean
    }
    class HttpHealthProbe {
        -HttpClient client
        -path
        -timeout
    }
    class PassiveHealthPolicy {
        -threshold
        -ejectionTime
        +recordSuccess(Backend)
        +recordFailure(Backend)
    }
    class ProxyService
    class TimeSource {
        <<interface>>
    }
    BackendRegistry o-- Backend
    Backend --> TimeSource
    HealthChecker --> BackendRegistry
    HealthChecker --> HealthProbe
    HealthProbe <|.. HttpHealthProbe
    ProxyService --> PassiveHealthPolicy
    PassiveHealthPolicy ..> Backend
```

### Backend availability: two independent reasons to be out of rotation

```mermaid
stateDiagram-v2
    [*] --> Healthy
    Healthy --> Unhealthy: K failed pings in a row (active)
    Unhealthy --> Healthy: M good pings in a row (active)
    Healthy --> Ejected: N consecutive failed requests (passive)
    Ejected --> Healthy: ejection time over
    Ejected --> Ejected: first failure after expiry re-ejects (probation)
    Ejected --> Healthy: active recovery clears ejection
    note right of Ejected
        isAvailable() = state is HEALTHY
        and not currently ejected
    end note
```

### Health checker round

```mermaid
sequenceDiagram
    participant S as Scheduler thread
    participant HC as HealthChecker
    participant V as Virtual threads
    participant B as Backends
    S->>HC: runOnce() every interval
    HC->>V: submit one ping per backend
    par in parallel
        V->>B: GET /health (timeout 1s)
    end
    V-->>HC: true/false per backend
    HC->>HC: update streaks, flip state if K failures or M successes
    HC->>HC: forget streaks of removed backends
```

## 3e. LLD — resilience (step 5)

```mermaid
classDiagram
    class CircuitBreaker {
        -volatile State state
        -volatile long openedAtNanos
        -volatile int probesIssued
        -boolean[] window
        +allowsTraffic() boolean
        +tryAcquirePermission() boolean
        +recordSuccess()
        +recordFailure()
        +state() State
    }
    class State {
        <<enum>>
        CLOSED
        OPEN
        HALF_OPEN
    }
    class CircuitBreakerSettings {
        <<record>>
        windowSize
        minimumCalls
        failureRatePercent
        openDuration
        halfOpenProbes
    }
    class RetryPolicy {
        -maxAttempts
        -initialBackoff
        -multiplier
        -maxBackoff
        +canRetry(method, attemptsMade) boolean
        +backoff(attemptsMade) Duration
        +isIdempotent(method) boolean
    }
    class Backend {
        +circuitBreaker() CircuitBreaker
        +isAvailable() boolean
    }
    class ProxyService {
        +forward(ProxyRequest) ProxyResponse
        -attempt(backend, request) Outcome
        -selectBackend(request, tried, denied)
    }
    CircuitBreaker --> State
    CircuitBreaker --> CircuitBreakerSettings
    CircuitBreaker --> TimeSource
    Backend --> CircuitBreaker
    ProxyService --> RetryPolicy
    ProxyService --> LoadBalancerManager
    ProxyService --> PassiveHealthPolicy
    ProxyService ..> CircuitBreaker : permission and results
```

### Circuit breaker state machine

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: failure rate over last N calls >= threshold<br/>and at least M calls seen
    OPEN --> HALF_OPEN: open duration passed<br/>(first caller after cooldown)
    HALF_OPEN --> CLOSED: all K probes succeeded<br/>(window cleared)
    HALF_OPEN --> OPEN: any probe failed<br/>(cooldown restarts)
    note right of OPEN
        calls refused at once
        load balancer skips this backend
    end note
    note right of HALF_OPEN
        only K probe calls allowed
        others are re-routed
    end note
```

### Retry loop inside `ProxyService.forward`

```mermaid
flowchart TD
    S([forward request]) --> C[choose backend<br/>exclude tried + denied]
    C --> N{backend found?}
    N -- no, none tried yet --> E503([503 No healthy backend])
    N -- no, but some tried --> LAST
    N -- yes --> B[build backend request<br/>bad request = 400]
    B --> P{circuit grants permission?}
    P -- no --> D[add to denied] --> C
    P -- yes --> A[attempts++<br/>call backend<br/>report success or failure<br/>to breaker + passive health]
    A --> OK{failed?<br/>IO error, timeout, 5xx}
    OK -- no --> RET([return response<br/>X-Gateway-Attempts])
    OK -- yes --> R{idempotent method<br/>and attempts < max?}
    R -- no --> LAST
    R -- yes --> W[sleep random 0..backoff limit] --> C
    LAST{last outcome} -->|IO error or timeout| E5([502 / 504])
    LAST -->|5xx answer| PASS([pass backend 5xx through])
```

## 3f. LLD — metrics and admin (step 6)

```mermaid
classDiagram
    class MetricsFilter {
        <<OncePerRequestFilter order +10>>
        #doFilterInternal()
    }
    class MetricsRegistry {
        -LongAdder totalRequests
        -ConcurrentHashMap statusCounts
        -LatencyHistogram latency
        -RecentRate recentRate
        +recordRequest(status, latencyNanos)
        +snapshot() MetricsSnapshot
    }
    class LatencyHistogram {
        -LongAdder[] buckets
        +record(latencyNanos)
        +percentileMs(p) long
    }
    class RecentRate {
        -AtomicLongArray slotSecond
        -AtomicLongArray slotCount
        +record(epochSecond)
        +perSecond(now) double
    }
    class MetricsSnapshot {
        <<record>>
    }
    class AdminKeyFilter {
        <<OncePerRequestFilter order +5>>
        -byte[] expectedKey
    }
    class AdminController {
        +metrics()
        +backends()
        +addBackend()
        +removeBackend()
        +config()
        +switchLoadBalancer()
        +updateRateLimit()
    }
    class AdminExceptionHandler
    MetricsFilter --> MetricsRegistry
    MetricsRegistry --> LatencyHistogram
    MetricsRegistry --> RecentRate
    MetricsRegistry ..> MetricsSnapshot
    AdminController --> MetricsRegistry
    AdminController --> BackendRegistry
    AdminController --> LoadBalancerManager
    AdminController --> RateLimitManager
    AdminExceptionHandler ..> AdminController : handles errors of
    AdminKeyFilter ..> AdminController : guards
```

### Filter chain (outermost first)

```mermaid
flowchart LR
    R([HTTP request]) --> A{path?}
    A -- /admin/** --> AK[AdminKeyFilter<br/>401 / 403 or continue] --> AC[AdminController]
    A -- /api/** --> MF[MetricsFilter<br/>start timer] --> RF[RateLimitFilter<br/>429 or continue] --> PC[ProxyController]
    PC -. response .-> MF
    RF -. 429 response .-> MF
    MF -- record status + latency --> M[(MetricsRegistry)]
```

### Latency histogram

```mermaid
flowchart LR
    L([latency 37 ms]) --> F[find first bound >= 37]
    F --> B[(bucket 50 ms<br/>LongAdder.increment)]
    subgraph Buckets
        b1[1] --- b2[2] --- b3[5] --- b4[10] --- b5[25] --- B --- b7[75] --- b8[100] --- b9[...] --- bo[overflow]
    end
    P([p99?]) --> W[walk buckets adding counts<br/>until count >= ceil 0.99 x total]
    W --> U[return that bucket's upper bound]
```

## 3g. LLD — load tester (step 7)

```mermaid
classDiagram
    class LoadTester {
        +main(args)
    }
    class LoadTestConfig {
        <<record>>
        URI target
        int concurrency
        Duration duration
        String apiKey
        +parse(args) LoadTestConfig
    }
    class LoadTestRunner {
        -HttpClient client
        +run(config) LoadTestResult
        -work(request, deadline) WorkerStats
    }
    class WorkerStats {
        <<thread-confined>>
        long success
        long rateLimited
        long serverErrors
        long networkErrors
        long[] latencies
    }
    class LoadTestResult {
        <<record>>
        +total() long
        +errors() long
        +requestsPerSecond() double
    }
    class Percentiles {
        +nearestRank(sorted, p) long
    }
    class ReportFormatter {
        +format(config, result) String
    }
    LoadTester --> LoadTestConfig
    LoadTester --> LoadTestRunner
    LoadTester --> ReportFormatter
    LoadTestRunner --> WorkerStats : one per virtual thread
    LoadTestRunner ..> LoadTestResult : merges into
    ReportFormatter --> Percentiles
    ReportFormatter --> LoadTestResult
```

```mermaid
sequenceDiagram
    participant M as main thread
    participant W as N virtual threads
    participant G as Gateway :8080
    M->>W: start N workers (deadline = now + duration)
    loop until deadline
        W->>G: GET url (X-API-Key optional)
        G-->>W: status (2xx / 429 / 5xx) or IO error
        W->>W: update own WorkerStats, store latency if 2xx
    end
    W-->>M: WorkerStats (via Future.get)
    M->>M: merge counters, concatenate and sort latencies
    M->>M: print table (nearest-rank p50 / p95 / p99)
```

### Sliding window counter (step 8)

```mermaid
classDiagram
    class RateLimiter {
        <<interface>>
        +tryAcquire(key) RateLimitResult
        +removeIdleKeys() int
        +trackedKeys() int
    }
    class TokenBucketRateLimiter
    class SlidingWindowRateLimiter {
        -ConcurrentHashMap windows
        -limit
        -windowNanos
        -retryAfterSeconds(state, elapsed) long
    }
    class WindowState {
        <<record>>
        long windowIndex
        long previousCount
        long currentCount
    }
    class RateLimitSettings {
        <<record>>
        algorithm
        capacity
        refillPerSecond
        windowLimit
        window
    }
    class RateLimitManager {
        -volatile Active active
        -create(settings) RateLimiter
    }
    RateLimiter <|.. TokenBucketRateLimiter
    RateLimiter <|.. SlidingWindowRateLimiter
    SlidingWindowRateLimiter --> WindowState
    RateLimitManager --> RateLimitSettings
    RateLimitManager ..> RateLimiter : creates
```

```mermaid
flowchart TD
    A([tryAcquire key]) --> B[read stored state<br/>windowIndex, previous, current]
    B --> C[roll to current window index<br/>same: keep, next: previous = current, current = 0,<br/>idle 2+ windows: both 0]
    C --> D[fraction f = elapsed in window / window length<br/>estimate = previous x 1 - f + current]
    D --> E{estimate + 1 <= limit ?}
    E -- no --> R([REJECT 429<br/>Retry-After solved from the inequality])
    E -- yes --> F[new state = same window, current + 1]
    F --> G{compareAndSet}
    G -- ok --> OK([ALLOW remaining = limit - estimate - 1])
    G -- lost race --> B
```

## 4. Request flow: basic path (steps 1 and 2)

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

## 5. Complete request flow with every protection (final system)

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant MF as MetricsFilter
    participant RF as RateLimitFilter
    participant PS as ProxyService
    participant LB as LoadBalancer
    participant CB as CircuitBreaker (per backend)
    participant B1 as Backend A
    participant B2 as Backend B

    C->>MF: GET /api/hello
    MF->>MF: start timer
    MF->>RF: continue
    alt rate limit exceeded
        RF-->>MF: 429 + Retry-After
        MF-->>C: 429 (counted in metrics)
    else allowed
        RF->>PS: forward(request)
        PS->>LB: choose(excluding tried)
        LB-->>PS: Backend A (healthy, not ejected, circuit allows)
        PS->>CB: tryAcquirePermission()
        CB-->>PS: yes
        PS->>B1: HTTP request (X-Forwarded-For, X-Request-Id)
        B1-->>PS: 500
        PS->>CB: recordFailure()  (also passive health policy)
        Note over PS: GET is idempotent and attempts < max:<br/>sleep random 0..backoff limit
        PS->>LB: choose(excluding A)
        LB-->>PS: Backend B
        PS->>B2: HTTP request
        B2-->>PS: 200
        PS->>CB: recordSuccess()
        PS-->>MF: 200 + X-Backend-Id B + X-Gateway-Attempts 2
        MF->>MF: record status + latency
        MF-->>C: 200
    end
```
