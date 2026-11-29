# Architecture overview: HLD, LLD, flows and what is left

One page to understand the whole system. Read top to bottom: big picture first, details later.
(All diagrams are Mermaid; GitHub and the VS Code Markdown preview render them. More detailed per-package diagrams are in [design.md](design.md).)

---

## 1. The big picture in one diagram (architecture)

**Idea:** clients talk to ONE address (the gateway). The gateway decides *whether* the request is allowed (rate limit),
*who* serves it (load balancer), *whether that server is safe to use* (health + circuit breaker), and *what to do when it fails* (retry).

```mermaid
flowchart LR
    C([Client]) -->|"1. HTTP request :8080"| GW

    subgraph GW["GATEWAY (one JVM, Spring MVC + virtual threads)"]
        direction TB
        A["A. Metrics filter<br/>(timer + counters)"]
        B["B. Rate limiter filter<br/>(429 if too many)"]
        P["C. Proxy<br/>(pick backend, forward, retry)"]
        A --> B --> P
    end

    P -->|"2. forwarded request"| S1["Backend 8081"]
    P --> S2["Backend 8082"]
    P --> S3["Backend 8083"]
    S1 -->|"3. response"| P
    P -->|"4. response + X-Request-Id, X-Backend-Id"| C

    H["Health checker<br/>(pings /health every 5 s)"] -. watches .-> S1
    H -. watches .-> S2
    H -. watches .-> S3
    O([Operator]) -->|"X-Admin-Key"| AD["Admin API<br/>/admin/**"]
    AD -. changes settings of .-> GW
```

---

## 2. HLD: the main building blocks and who talks to whom

```mermaid
flowchart TB
    subgraph Edge["EDGE: cheap checks first"]
        MF["MetricsFilter"]
        RF["RateLimitFilter"]
        AF["AdminKeyFilter"]
    end

    subgraph Routing["ROUTING: where does it go?"]
        PC["ProxyController"]
        PS["ProxyService"]
        LBM["LoadBalancerManager<br/>RR / WRR / LeastConn / ConsistentHash"]
    end

    subgraph Safety["SAFETY: is it safe to use?"]
        HC["HealthChecker (active)"]
        PH["PassiveHealthPolicy"]
        CB["CircuitBreaker (one per backend)"]
        RP["RetryPolicy"]
    end

    subgraph State["SHARED IN-MEMORY STATE"]
        REG[("BackendRegistry<br/>list of Backend objects")]
        RLS[("Rate limit buckets<br/>per client key")]
        MR[("MetricsRegistry<br/>counters + histogram")]
    end

    MF --> RF --> PC --> PS
    PS --> LBM --> REG
    PS --> CB
    PS --> PH
    PS --> RP
    HC --> REG
    PH --> REG
    RF --> RLS
    MF --> MR
    AF --> AC["AdminController"]
    AC --> REG
    AC --> LBM
    AC --> RLS
    AC --> MR
```

| Layer | Question it answers | Classes |
| --- | --- | --- |
| Edge | May this request even start? | `MetricsFilter`, `RateLimitFilter`, `AdminKeyFilter` |
| Routing | Which backend gets it? | `ProxyController`, `ProxyService`, `LoadBalancerManager` + 4 strategies |
| Safety | Is that backend safe, and what if it fails? | `HealthChecker`, `PassiveHealthPolicy`, `CircuitBreaker`, `RetryPolicy` |
| State | Where do the numbers live? | `BackendRegistry`/`Backend`, rate-limiter maps, `MetricsRegistry` (all in memory) |
| Operations | How does a human control it? | `AdminController`, `application.yml`, `scripts/`, `deploy/` |

---

## 3. LLD: package dependencies (who imports whom)

```mermaid
flowchart LR
    config --> proxy
    config --> lb
    config --> health
    config --> ratelimit
    config --> resilience
    config --> metrics
    proxy --> lb
    proxy --> health
    proxy --> resilience
    lb --> health
    health --> lb
    health --> resilience
    ratelimit --> common
    health --> common
    resilience --> common
    metrics --> common
    admin --> health
    admin --> lb
    admin --> ratelimit
    admin --> metrics
```

- `config` is the wiring package: it creates all beans and turns YAML into settings objects.
- `common` only holds `TimeSource` (the injectable clock).
- Honest note: `lb` and `health` depend on each other (`LoadBalancer` needs `Backend`; `BackendRegistry.eligible()` takes a `RequestContext` from `lb`). It is a small, known cycle; splitting `Backend` into its own package would remove it.

### Key classes and their jobs (LLD cheat sheet)

```mermaid
classDiagram
    class ProxyService {
        +forward(request) ProxyResponse
        -selectBackend()
        -attempt()
    }
    class LoadBalancer {
        <<interface>>
        +choose(ctx) Optional~Backend~
    }
    class BackendRegistry {
        -volatile List~Backend~
        +add() remove() all() eligible()
    }
    class Backend {
        id url weight
        activeConnections
        state ejectedUntil
        +isAvailable()
    }
    class CircuitBreaker {
        +allowsTraffic()
        +tryAcquirePermission()
        +recordSuccess() recordFailure()
    }
    class RateLimiter {
        <<interface>>
        +tryAcquire(key)
    }
    class HealthChecker {
        +runOnce()
    }
    class PassiveHealthPolicy {
        +recordSuccess() recordFailure()
    }
    class RetryPolicy {
        +canRetry() backoff()
    }
    class MetricsRegistry {
        +recordRequest(status, latency)
        +snapshot()
    }
    ProxyService --> LoadBalancer
    ProxyService --> CircuitBreaker
    ProxyService --> PassiveHealthPolicy
    ProxyService --> RetryPolicy
    LoadBalancer --> BackendRegistry
    BackendRegistry o-- Backend
    Backend --> CircuitBreaker
    HealthChecker --> BackendRegistry
    LoadBalancer <|.. RoundRobin
    LoadBalancer <|.. WeightedRR
    LoadBalancer <|.. LeastConnections
    LoadBalancer <|.. ConsistentHash
    RateLimiter <|.. TokenBucket
    RateLimiter <|.. SlidingWindow
```

---

## 4. Flows

### 4.1 Normal request

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant F as Filters (metrics, rate limit)
    participant P as ProxyService
    participant L as LoadBalancer
    participant B as Backend
    C->>F: GET /api/hello
    F->>F: take 1 token for this API key / IP
    F->>P: allowed
    P->>L: choose a backend (healthy, not ejected, circuit not OPEN)
    L-->>P: Backend 8082
    P->>B: forward (+X-Forwarded-For, X-Request-Id)
    B-->>P: 200 body
    P-->>F: 200 (+X-Backend-Id, X-Gateway-Attempts: 1)
    F->>F: record status + latency
    F-->>C: 200
```

### 4.2 Decision flow inside the proxy (what happens on failure)

```mermaid
flowchart TD
    S([request arrives at ProxyService]) --> RL{rate limit ok?}
    RL -- no --> R429([429 + Retry-After])
    RL -- yes --> CH[choose backend]
    CH --> AV{any eligible backend?}
    AV -- no --> R503([503 no healthy backend])
    AV -- yes --> CBP{circuit grants permission?}
    CBP -- no --> CH
    CBP -- yes --> CALL[call backend]
    CALL --> RES{result}
    RES -- "2xx / 3xx / 4xx" --> OK([return answer])
    RES -- "5xx / timeout / connection error" --> REP[tell circuit breaker + passive health]
    REP --> IDEM{"GET HEAD PUT DELETE<br/>and attempts below 3 ?"}
    IDEM -- no --> FAIL([return last error: 5xx as is, 502, or 504])
    IDEM -- yes --> WAIT[wait random 0..backoff] --> CH
```

### 4.3 Life of a backend: how it leaves and comes back

```mermaid
flowchart LR
    U([Backend UP]) -->|"killed"| F1["requests fail: 502"]
    F1 -->|"3 failures in a row"| E["EJECTED 30 s<br/>(passive)"]
    F1 -->|"failure rate over 50 percent of last 10 calls"| O["circuit OPEN 10 s"]
    E --> D["3 failed pings:<br/>UNHEALTHY (active)"]
    D -->|"backend restarted"| G["2 good pings"]
    G --> H([HEALTHY again: back in rotation])
    O -->|"after 10 s"| HO["HALF_OPEN: 3 probe requests"]
    HO -->|"all succeed"| CL([circuit CLOSED])
    HO -->|"one fails"| O
```

### 4.4 Operator changes something at runtime

```mermaid
sequenceDiagram
    participant Op as Operator
    participant AF as AdminKeyFilter
    participant AC as AdminController
    participant M as Manager / Registry
    Op->>AF: PUT /admin/lb  (X-Admin-Key)
    AF->>AF: key + optional IP allow list ok?
    AF-->>Op: 401 / 403 if not
    AF->>AC: ok
    AC->>M: switchTo(CONSISTENT_HASH)  (one volatile write)
    M-->>AC: done
    AC-->>Op: 200 new config
    Note over M: requests already running finish with the old strategy,<br/>new requests use the new one
```

---

## 5. Threads and shared state (the concurrency map)

| Thread | Does | Touches |
| --- | --- | --- |
| Tomcat request threads (virtual, one per request) | filters, proxy, retries | reads `BackendRegistry` snapshot; atomics on `Backend`; rate-limit maps; metrics counters |
| `health-checker` (1 platform daemon thread) + short-lived virtual ping threads | pings, flips `Backend.state` | `BackendRegistry` (read), `Backend.state` (write), its own streak map (only this thread) |
| `rate-limit-cleanup` (1 daemon thread) | removes idle keys | rate-limit maps |
| Admin request thread | add/remove backend, switch algorithm, change limits | `BackendRegistry` (writes under `synchronized`), volatile managers |
| `HttpClient` internal tasks | non-blocking I/O plumbing | none of our state |

| Shared thing | Technique | Why safe |
| --- | --- | --- |
| backend list | immutable `List` in a `volatile`; writers `synchronized` | readers get a consistent snapshot without locks |
| `activeConnections`, failure streaks | `AtomicInteger` | lock-free counters, decrement in `finally` |
| request/failure totals, status counts, histogram | `LongAdder` | many writers, rare readers |
| token bucket / sliding window per key | immutable state + `AtomicReference` CAS | lock-free, no lost updates |
| active LB / rate limiter | `volatile` reference | one write swaps it for everyone |
| circuit breaker state | `synchronized` per backend + volatile peek | transitions touch several fields; peek stays lock-free |
| smooth weighted RR weights | small `synchronized` block | all weights updated as one step |
| health streaks | single-thread confinement | only the health thread uses them |

---

## 6. What is done and what is left

### Done (all nine steps, 173 tests passing)

- Proxy core, 4 load balancers, 2 rate limiters, active + passive health checks, circuit breaker, retries, metrics, admin API, load tester, README, deployment guide.
- Docs: `backend.md`, `frontend.md`, `Questions.md`, `design.md`, this page, README.

### Left for YOU (cannot be done by code alone)

| # | Task | Where / how |
| --- | --- | --- |
| 1 | Open pull requests (or merge `step-9-readme-deploy` into `main`) | GitHub; branches are stacked, merge in order 1 → 9 (plus `docs-architecture-overview`) |
| 2 | Measure the benchmark numbers | README "Benchmarks" table; run the load tester from a separate machine |
| 3 | Deploy to EC2 and write the public URL in README | [deployment.md](deployment.md) (written, not yet run on a real instance) |
| 4 | Change the dev admin key | `GATEWAY_ADMIN_APIKEY` |
| 5 | Record a short demo GIF (kill a backend while load runs) | README / resume |
| 6 | Read `Questions.md` and be able to explain each class | start with sections 2, 3, 6, 7, 9 |
| 7 | Fill the resume bullet with real numbers only | README bottom |

### Not built on purpose (good "what next?" answers in an interview)

- Shared rate limiting across several gateways (Redis + Lua script).
- Streaming of large bodies; retry budget; per-route circuit breakers.
- Persisting admin changes; Prometheus/Micrometer export; service discovery; TLS inside the gateway.
