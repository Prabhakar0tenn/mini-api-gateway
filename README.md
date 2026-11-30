# Mini API Gateway

A reverse-proxy **API gateway written from scratch in Java 21 / Spring Boot 4.2**: custom load balancing, rate limiting,
active + passive health checks, a circuit breaker with retries, metrics and a secured admin API.
No Spring Cloud Gateway, no Resilience4j, no Bucket4j, no Redis, no Docker, no database: every algorithm is hand-written
and in memory, so the interesting parts (concurrency, trade-offs) are visible in the code.

## Features

| Area | What it does |
| --- | --- |
| Proxy core | forwards everything under `/api/**` (method, path, query, body, headers preserved; hop-by-hop headers stripped), adds `X-Forwarded-For` / `X-Request-Id`, answers 502 / 503 / 504 on backend problems |
| Load balancing | Strategy pattern: Round Robin, Smooth Weighted Round Robin, Least Connections, Consistent Hashing (TreeMap ring + virtual nodes). Switchable at runtime |
| Rate limiting | Token Bucket and Sliding Window Counter, lock-free (CAS on immutable state), per API key or IP, idle-key cleanup, `429` + `Retry-After` + `X-RateLimit-*` |
| Health checks | active pings (K failures down, M successes up) + passive ejection after N consecutive failures (with a cap so the whole fleet is never ejected) |
| Resilience | per-backend circuit breaker (CLOSED / OPEN / HALF_OPEN), retries for idempotent methods on a different backend with exponential backoff + jitter |
| Observability | `/admin/metrics`: totals, req/s (10 s), status codes, 429 count, p50/p95/p99 (lock-free histogram), per-backend stats |
| Admin API | add/remove backends, switch algorithms, change limits at runtime; protected by `X-Admin-Key` (+ optional IP allow list) |
| Load tester | separate module: virtual threads + `HttpClient`, exact percentiles |

## Architecture

```mermaid
flowchart LR
    Client([Client / Load tester]) -->|HTTP :8080| GW

    subgraph GW[Gateway JVM  -Xmx128m  Spring MVC + virtual threads]
        direction TB
        MF[MetricsFilter]
        RL[RateLimitFilter<br/>token bucket or sliding window]
        PC[ProxyController<br/>/api/**]
        PS[ProxyService<br/>retry loop]
        LB[LoadBalancerManager<br/>RR / WRR / LeastConn / ConsistentHash]
        CB[CircuitBreaker per backend]
        REG[(BackendRegistry<br/>in memory)]
        HC[HealthChecker<br/>scheduled pings]
        MET[MetricsRegistry]
        ADM[AdminController<br/>/admin/**]
        MF --> RL --> PC --> PS
        PS --> LB --> REG
        PS --> CB
        MF --> MET
        HC --> REG
        ADM --> REG
        ADM --> LB
        ADM --> RL
        ADM --> MET
    end

    PS -->|java.net.http.HttpClient| B1[Backend :8081]
    PS --> B2[Backend :8082]
    PS --> B3[Backend :8083]
    HC -. GET /health .-> B1
    HC -. GET /health .-> B2
    HC -. GET /health .-> B3
    Operator([Operator + X-Admin-Key]) --> ADM
```

More diagrams (HLD, class diagrams per package, state machines, request flow) are in [docs/design.md](docs/design.md).
For a one-page explanation (HLD, LLD, flows, thread map, what is left) start with [docs/architecture-overview.md](docs/architecture-overview.md).
**Beginner study guide (double-click to open in the browser, works offline):** [study-guide.html](study-guide.html). It needs the `docs/assets/` folder next to it.

### One request, step by step

1. `MetricsFilter` starts a timer; `RateLimitFilter` takes a token/permit for the caller (API key, else IP). No permit: **429**, backend never touched.
2. `ProxyService` asks the active `LoadBalancer` for a backend that is **healthy, not ejected and has a non-OPEN circuit**. None: **503**.
3. The circuit breaker grants permission, the request is forwarded with `HttpClient` (timeouts configurable).
4. Failure (IO error, timeout, 5xx) is reported to the breaker and the passive health policy. For GET/HEAD/PUT/DELETE the gateway waits a random backoff and retries on a **different** backend.
5. The answer goes back with `X-Request-Id`, `X-Backend-Id`, `X-Gateway-Attempts`; metrics record status and latency.

## Repository layout

```text
gateway/        the gateway (packages: proxy, lb, ratelimit, health, resilience, metrics, admin, config, common)
demo-backend/   tiny Spring Boot backend: /health, /api/hello, /api/slow?ms=, /api/fail?rate=, POST /api/echo
load-tester/    plain Java load generator
deploy/         systemd unit files + env example for EC2
scripts/        run-local.ps1 / stop-local.ps1 (Windows)
docs/           design.md (Mermaid diagrams), deployment.md
backend.md      step-by-step build log with every design decision and its reason
frontend.md     the client/operator contract (there is no UI): endpoints, headers, status codes, curl examples
Questions.md    interview question bank grouped by area, with short answers
context.md      original project brief and the master prompt
```

## How to run

Requirements: **JDK 21**. Maven is not needed separately: the repo contains the Maven wrapper (`mvnw`).

```powershell
.\mvnw.cmd clean verify          # build everything and run all tests
.\scripts\run-local.ps1          # starts demo backends 8081, 8082, 8083 and the gateway on 8080
curl.exe -i http://localhost:8080/api/hello          # run it a few times: X-Backend-Id rotates
.\scripts\stop-local.ps1
```

Or by hand (one terminal each):

```powershell
java -jar demo-backend\target\demo-backend-0.0.1-SNAPSHOT.jar 8081     # first argument = port; also 8082, 8083
java -jar gateway\target\gateway-0.0.1-SNAPSHOT.jar
```

Things to try (details and more examples in [frontend.md](frontend.md)):

```powershell
# rate limiting: default 100 burst, 50/s per client -> 429 after the burst
1..150 | % { curl.exe -s -o NUL -w "%{http_code} " http://localhost:8080/api/hello }

# kill a backend: a few errors, then the gateway routes around it (watch logs\gateway.log)
.\scripts\stop-local.ps1 -Port 8082
1..9 | % { curl.exe -s -o NUL -w "%{http_code} " http://localhost:8080/api/hello }

# operator API (dev key is "dev-admin-key": change it!)
curl.exe -H "X-Admin-Key: dev-admin-key" http://localhost:8080/admin/metrics
curl.exe -X PUT -H "X-Admin-Key: dev-admin-key" -H "Content-Type: application/json" -d '{\"algorithm\":\"CONSISTENT_HASH\"}' http://localhost:8080/admin/lb

# load test
java -jar load-tester\target\load-tester-0.0.1-SNAPSHOT.jar http://localhost:8080/api/hello 50 30s
```

Configuration lives in [gateway/src/main/resources/application.yml](gateway/src/main/resources/application.yml) (every key is explained in [frontend.md](frontend.md)); any key can be overridden with an environment variable, e.g. `GATEWAY_LOADBALANCING_ALGORITHM=LEAST_CONNECTIONS`.

## Tests

`.\mvnw.cmd clean verify` runs unit tests, concurrency tests and integration tests (real gateway on a random port in front of stub backends, real HTTP).

| Requirement | Where |
| --- | --- |
| each LB algorithm: distribution, weights, key stability when a node is added | `lb/*LoadBalancerTest` |
| 100 threads hammering the token bucket (and the sliding window): never more than allowed | `ratelimit/TokenBucketConcurrencyTest`, `SlidingWindowRateLimiterTest` |
| circuit breaker transitions with a fake clock | `resilience/CircuitBreakerTest` |
| gateway + 2 stub backends: routing, 429, 503 when all backends are down | `proxy/ProxyIntegrationTest`, `ratelimit/RateLimitIntegrationTest`, `health/ActiveHealthIntegrationTest` |

Time is always injected (`TimeSource`), so tests move a fake clock instead of sleeping.

## Benchmarks (fill in with your own measurements)

Nothing in this table is invented: the cells are empty until measured. Method for every row: run the load tester from a
**separate machine**, warm up first, repeat 3 times, and note the hardware.

| Hardware / JVM flags | | |
| --- | --- | --- |
| Gateway machine (e.g. EC2 t3.micro) | | |
| Backends | 3 demo backends, `-Xmx128m` | |
| Load tester machine | | |

| # | Measurement | How to measure | Result |
| --- | --- | --- | --- |
| 1 | Max throughput, 3 backends, Round Robin (req/s) | raise the rate limit first (see frontend.md), then `load-tester <url> <concurrency> 60s`; increase concurrency until req/s stops growing | |
| 2 | p50 latency at that load (ms) | load tester output | |
| 3 | p95 latency (ms) | load tester output | |
| 4 | p99 latency (ms) | load tester output | |
| 5 | Same test with Least Connections | switch with `PUT /admin/lb`, repeat | |
| 6 | Seconds until traffic is fully rerouted after killing a backend | run the load tester, `stop-local.ps1 -Port 8082` (or `systemctl stop`), read the error count / log timestamps (`Ejecting`, `UNHEALTHY`) | |
| 7 | Rate limiter accuracy: limit 100/s, 1000 sent, how many allowed / blocked | token bucket capacity 100, refill 100; send 1000 with the load tester and read "Rate limited (429)" | |
| 8 | Consistent hashing: % of keys moved when a 4th backend is added | `.\mvnw.cmd -pl gateway test -Dtest=ConsistentHashLoadBalancerTest` prints the percentage (ideal for 3→4 nodes: 25 %) | |
| 9 | Memory per JVM with `-Xmx128m` (RSS, MB) | `ps -o pid,rss,cmd -C java` on the server under load | |

## Design decisions in one page

- **Spring MVC + virtual threads**, not WebFlux: a gateway mostly waits on I/O; virtual threads give the scalability with simple blocking code.
- **Lock-free hot paths**: `AtomicInteger`/`LongAdder`/`volatile` immutable snapshots/CAS on immutable state. The only `synchronized` blocks are justified and commented (registry writes, smooth weighted RR, circuit breaker transitions).
- **Injected time everywhere** (`TimeSource`): deterministic tests, no `Thread.sleep` in unit tests.
- **Fail safe**: empty admin key disables the admin API; ejection cap prevents ejecting every backend; retries only for idempotent methods; body size limit (413).
- Every decision, with the alternative that was rejected, is in [backend.md](backend.md).

## Known limitations and what I would do next

- **Single instance, in-memory state.** For several gateway instances the rate limiter needs a shared store: *Redis with an atomic Lua script* (check + decrement in one step); health/circuit state would also need sharing or per-instance tolerance.
- Bodies are buffered in memory (simple, enables retries); streaming would be needed for large uploads. Limit: `gateway.proxy.max-request-body`.
- Admin changes are not persisted; metrics are not exported (Prometheus/Micrometer would be the next step).
- Closed-loop load tester (see the note in [backend.md](backend.md) step 7); retry budget not implemented.
- Backends are configured statically; service discovery (Consul/Kubernetes) would replace `gateway.backends`.
- Plain HTTP only. Terminate TLS in front (ALB / reverse proxy) or configure Spring Boot SSL.

## Deployment

EC2 t3.micro, systemd units, `-Xmx128m` per JVM, security group with only port 8080 public:
see [docs/deployment.md](docs/deployment.md) and [deploy/](deploy/).

## Resume bullet (fill in your real numbers)

> Built a reverse-proxy API gateway in Java 21 / Spring Boot with pluggable load balancing (round-robin, weighted, least-connections, consistent hashing), lock-free token-bucket and sliding-window rate limiting, active/passive health checks and a circuit breaker with jittered retries; load-tested to **[X] req/s at p99 [Y] ms**; deployed on AWS EC2.

Only write numbers you measured (table above) and be ready to explain how.
