# Mini API Gateway (Java 21 + Spring Boot)

*Resume project: reverse proxy + load balancer + rate limiter + health checks + circuit breaker, sab khud ka likha hua.*

---

# PART 1: Tumhare liye (human guide)

## 1. Ye project kyun?

- Amazon/Microsoft jaisi companies CRUD app se zyada **systems thinking** dekhti hain: concurrency, algorithms, tradeoffs.
- Load balancer, rate limiter, circuit breaker system design interviews ke classic topics hain. Tum inhe asli mein bana ke dikhaoge.
- **Kuch download nahi**: sirf JDK 21 + Maven + IDE. Redis, Kafka, Docker, Postgres kuch nahi chahiye.
- Rule: Spring Cloud Gateway ya Resilience4j **use mat karna**. Sab khud likho, warna resume pe sirf "config kiya" dikhega.

## 2. Kya banega (features)

| # | Feature | Details |
| --- | --- | --- |
| 1 | Reverse proxy core | Request aati hai, backend pe forward hoti hai, response wapas. Connect/read timeouts ke saath |
| 2 | Load balancing (Strategy pattern) | Round Robin, Weighted Round Robin, Least Connections, Consistent Hashing (TreeMap + virtual nodes) |
| 3 | Rate limiter | Token Bucket + Sliding Window Counter, per-IP / per-API-key, thread-safe, purani entries ka cleanup, `429` + `Retry-After` + `X-RateLimit-Remaining` headers |
| 4 | Health checks | Active (scheduled ping) + passive (3 consecutive failures pe eject), recover hone pe wapas add |
| 5 | Circuit breaker | CLOSED, OPEN, HALF\_OPEN state machine + retry with exponential backoff |
| 6 | Admin API | Runtime pe backend add/remove, config dekho, metrics (req/s, p50/p95/p99, 429 count) |
| 7 | Load tester | Java 21 virtual threads se chhota client, same project mein. JMeter/wrk ki zarurat nahi |
| 8 | Demo backend | Chhota Spring Boot app, 3 baar chalega (8081, 8082, 8083), latency/failure simulate kar sakta hai |

## 3. Architecture

```
Client --> [ Gateway :8080 ]
             |-- RateLimitFilter  (Token Bucket / Sliding Window)
             |-- LoadBalancer     (RR / WRR / LeastConn / ConsistentHash)
             |-- CircuitBreaker   (per backend)
             |-- HealthChecker    (scheduled + passive)
             |-- MetricsRegistry  (latency histogram, counters)
             v
        Backend :8081   Backend :8082   Backend :8083

Admin API: /admin/backends, /admin/metrics, /admin/config
```

## 4. Suggested package structure

```
com.prabhakar.gateway
 |- proxy/        ProxyController, ProxyService (forwarding, timeouts)
 |- lb/           LoadBalancer (interface), RoundRobin, WeightedRoundRobin,
 |                LeastConnections, ConsistentHash
 |- ratelimit/    RateLimiter (interface), TokenBucket, SlidingWindowCounter, RateLimitFilter
 |- health/       HealthChecker, BackendRegistry, Backend (model)
 |- resilience/   CircuitBreaker, RetryPolicy
 |- metrics/      MetricsRegistry, LatencyHistogram
 |- admin/        AdminController
 |- config/       GatewayProperties
com.prabhakar.demobackend   (alag module/app)
com.prabhakar.loadtest      (alag main class)
```

## 5. Time plan (1 hafta, rush mein 3-4 din)

- **Din 1**: proxy core + Round Robin + Token Bucket + demo backend. Chalta hua dikhna chahiye.
- **Din 2**: Weighted RR, Least Connections, Consistent Hashing + unit tests.
- **Din 3**: Health checks (active + passive) + Circuit Breaker.
- **Din 4**: Sliding Window, metrics, admin API, load tester.
- **Din 5**: AWS deploy, README, architecture diagram, benchmark table.

## 6. Tech decisions

- Java 21, **Spring Boot 4.2.x** (Spring Framework 7), **Spring MVC + virtual threads** (`spring.threads.virtual.enabled=true`). Simple hai, blocking code chalta hai.
- **Boot 4 ke naye rules (3.x se fark):**
  - Boot 4 modular hai. Web starter ka naam ab `spring-boot-starter-webmvc` hai (pehle `spring-boot-starter-web`). Test ke liye `spring-boot-starter-webmvc-test` + `spring-boot-starter-test`.
  - Jackson 3 default hai: package `tools.jackson.*` (pehle `com.fasterxml.jackson.*`). Hum JSON ke liye Spring ke auto-configured converters hi use karenge, direct `ObjectMapper` kam se kam.
  - `RestTemplate` / `TestRestTemplate` deprecated. Hum waise bhi forwarding ke liye JDK `HttpClient` use kar rahe hain, aur tests mein bhi JDK `HttpClient`.
  - Servlet API 6.1 (`jakarta.servlet.*`), Tomcat 11 embedded.
- Parent POM: `spring-boot-starter-parent:4.2.0`. Maven wrapper (`mvnw`) repo mein hai, alag se Maven install karna zaroori nahi.
- HTTP forwarding ke liye JDK ka built-in `java.net.http.HttpClient`.
- State in-memory: `ConcurrentHashMap`, `AtomicInteger`, `AtomicLong`, `LongAdder`.
- Tests: JUnit 5. Concurrency test zaroor likho (100 threads ek saath, rate limiter ka count sahi aaye).
- README mein likho: *"Distributed version ke liye Redis + Lua script use karenge"*. Ye tradeoff discussion interviewer ko pasand aati hai.

## 7. AWS deploy (EC2 t3.micro)

1. `mvn clean package` se jars banao.
2. EC2 pe Java 21 install karo, jars copy karo.
3. Gateway + 3 demo backends ko alag ports pe `systemd` services banao.
4. 1 GB RAM hai, to har process pe `-Xmx128m` jaisa limit lagao.
5. Security group mein sirf gateway ka port kholo (8080). Backend ports band rakho.
6. Admin API ko public mat chhodo. API key ya IP restriction lagao.

## 8. Resume ke liye numbers (ASLI measure karna)

Load tester chalake ye measure karo aur README mein table banao:

- Max throughput (req/s) jab 3 backends hon
- p50 / p95 / p99 latency
- Backend kill karne ke baad traffic reroute hone mein kitne seconds lage
- Rate limiter ne kitne requests sahi block kiye (e.g. limit 100/s, 1000 bheje)
- Consistent hashing: backend add karne pe kitne % keys move hui

Resume bullet template (`[ ]` mein apne asli numbers daalo):

> Built a reverse-proxy API gateway in Java 21 / Spring Boot with pluggable load balancing (round-robin, least-connections, consistent hashing), lock-free token-bucket rate limiting, active/passive health checks and a circuit breaker; load-tested to \[X\] req/s at p99 \[Y\] ms; deployed on AWS EC2.

**Numbers invent mat karna.** Interviewer pooch sakta hai ki kaise measure kiya.

## 9. Interview mein ye sawaal aayenge, taiyar raho

1. Token Bucket vs Sliding Window: kab kaunsa? Burst handling ka fark?
2. Consistent hashing kyun? Virtual nodes kyun chahiye?
3. Least Connections mein race condition kaise bachaya?
4. Circuit breaker HALF\_OPEN mein kitni requests jaane dete ho aur kyun?
5. Gateway khud single point of failure hai, uska kya?
6. Multiple gateway instances pe rate limiter kaise chalega? (Jawab: shared store, Redis + Lua atomic script)
7. Virtual threads kyun? Platform threads se kya fayda?
8. Retry se thundering herd kaise bachaye? (Backoff + jitter)

## 10. Final checklist

Status after the 9 build steps (see `backend.md` for the evidence of each item):

- [x] Proxy end-to-end chal raha hai (3 backends): verified with real processes
- [x] 4 LB algorithms + unit tests
- [x] 2 rate limiters + concurrency tests
- [x] Health check + circuit breaker, demo mein backend kill karke dikhao (`scripts\stop-local.ps1 -Port 8082`)
- [x] Metrics + admin API
- [ ] Load test table README mein (tool ready, **numbers tumhe khud measure karne hain**)
- [ ] EC2 pe live, public URL README mein (guide: `docs/deployment.md`, abhi real instance pe run nahi hua)
- [ ] Architecture diagram (README mein hai) + demo GIF (khud record karo)

---

# PART 2: AI ke liye master prompt

*Neeche wala poora block copy karke Claude / Cursor / Copilot mein paste karo. Ek baar mein sab mat banwana. Prompt ke end mein diye gaye "Build order" ke hisaab se ek-ek step maango.*

```text
You are a senior Java backend engineer. Help me build "Mini API Gateway", a resume-grade systems project. Follow the spec strictly.

## GOAL
A reverse-proxy API gateway with custom load balancing, rate limiting, health checks and a circuit breaker, all implemented from scratch (no Spring Cloud Gateway, no Resilience4j, no Bucket4j, no Redis, no Docker, no Kafka, no database).

## TECH CONSTRAINTS
- Java 21, Spring Boot 4.2.x (parent spring-boot-starter-parent 4.2.0, Spring Framework 7), Maven (use the included mvnw wrapper), Spring MVC with virtual threads enabled (spring.threads.virtual.enabled=true).
- Boot 4 specifics: web starter is `spring-boot-starter-webmvc` (NOT spring-boot-starter-web); test starters are `spring-boot-starter-test` and `spring-boot-starter-webmvc-test`; Jackson 3 (`tools.jackson.*` packages); RestTemplate/TestRestTemplate are deprecated, so do not use them (use JDK HttpClient). Jakarta Servlet 6.1 (`jakarta.servlet.*`).
- Forward requests with java.net.http.HttpClient (connect timeout + request timeout configurable).
- All state in memory: ConcurrentHashMap, AtomicInteger/AtomicLong/LongAdder. No synchronized blocks on hot paths unless justified in a comment.
- Minimal dependencies: spring-boot-starter-webmvc, spring-boot-starter-test, lombok NOT used (plain Java records instead, easier to explain).
- JUnit 5 for tests.
- Base package: com.prabhakar (gateway: com.prabhakar.gateway, demo: com.prabhakar.demobackend, load tester: com.prabhakar.loadtest).
- Multi-module Maven project: `gateway`, `demo-backend`, `load-tester`.

## FEATURES

1. PROXY CORE
   - Gateway listens on :8080. Any request under /api/** is forwarded to a chosen backend (path, query, method, headers, body preserved; hop-by-hop headers stripped).
   - Add X-Forwarded-For and X-Request-Id headers.
   - Return 502 on backend connection error, 504 on timeout, 503 when no healthy backend is available.

2. LOAD BALANCING (interface `LoadBalancer { Optional<Backend> choose(RequestContext ctx); }`, Strategy pattern, selectable via config and at runtime via admin API)
   - RoundRobin (AtomicInteger, handle overflow)
   - WeightedRoundRobin (smooth weighted round robin, like nginx)
   - LeastConnections (per-backend AtomicInteger activeConnections, increment before forward, decrement in finally)
   - ConsistentHash (TreeMap ring, configurable virtual nodes, key = client IP or X-API-Key header; minimal key movement when a backend is added/removed)
   - Only healthy backends with a non-OPEN circuit are eligible.

3. RATE LIMITING (interface `RateLimiter { RateLimitResult tryAcquire(String key); }`)
   - TokenBucket: capacity, refillPerSecond, lazy refill using System.nanoTime(), lock-free via CAS on an immutable state or per-key atomic structure.
   - SlidingWindowCounter: window size, limit, weighted count of previous+current window.
   - Key = X-API-Key header if present, else client IP.
   - On rejection: HTTP 429, headers Retry-After, X-RateLimit-Limit, X-RateLimit-Remaining.
   - Background cleanup of idle keys so memory does not grow forever.
   - Implemented as a servlet Filter that runs before proxying.

4. HEALTH CHECKS
   - Active: scheduled task pings each backend's /health every N seconds; mark UNHEALTHY after K failures, HEALTHY after M successes.
   - Passive: if 3 consecutive proxied requests to a backend fail, eject it temporarily.
   - BackendRegistry holds backends (id, url, weight, state, activeConnections, counters), thread-safe.

5. CIRCUIT BREAKER (per backend, own implementation)
   - States: CLOSED, OPEN, HALF_OPEN.
   - CLOSED -> OPEN when failure rate/consecutive failures exceed threshold.
   - OPEN -> HALF_OPEN after a cooldown; HALF_OPEN allows a limited number of probe requests; success closes, failure re-opens.
   - Retry policy: max attempts, exponential backoff with jitter, retry only idempotent methods (GET/HEAD/PUT/DELETE) and only on a different backend if possible.

6. METRICS + ADMIN API (secured with a static admin API key header X-Admin-Key from config)
   - GET  /admin/metrics   -> total requests, req/s (last 10s), status code counts, 429 count, p50/p95/p99 latency, per-backend stats.
   - GET  /admin/backends  -> list with state, circuit state, active connections.
   - POST /admin/backends  -> add backend {url, weight}.
   - DELETE /admin/backends/{id}
   - PUT  /admin/lb        -> switch algorithm at runtime.
   - PUT  /admin/ratelimit -> change algorithm/limits at runtime.
   - Latency: lock-free histogram (fixed buckets with LongAdder) or a bounded ring buffer; explain the choice in a comment.

7. DEMO BACKEND (separate module)
   - Endpoints: GET /health, GET /api/hello (returns backend port/id), GET /api/slow?ms=500, GET /api/fail?rate=0.5, POST /api/echo.
   - Port from CLI arg so I can run 3 instances (8081, 8082, 8083).

8. LOAD TESTER (separate module, plain Java main class)
   - Uses virtual threads + HttpClient. Args: target URL, concurrency, duration, optional X-API-Key.
   - Prints total requests, req/s, error count, 429 count, p50/p95/p99 latency in a clean table.
   - Optional scenario flag to kill a backend mid-run is NOT needed; I will do it manually.

## TESTS REQUIRED
- Unit tests for each LB algorithm (distribution, weights, consistent-hash key stability when a node is added).
- Concurrency test: 100 threads hammering TokenBucket; total allowed must not exceed capacity + refill.
- Circuit breaker state transition tests (use an injectable Clock/time source).
- Integration test: start gateway + 2 stub backends, assert routing, 429 behaviour, and 503 when all backends are down.

## CODE QUALITY RULES
- Clean packages: proxy, lb, ratelimit, health, resilience, metrics, admin, config.
- Constructor injection, immutable config via @ConfigurationProperties records.
- Inject a Clock/TimeSource everywhere time is used so tests are deterministic.
- Short comments explaining WHY for every concurrency decision.
- No unnecessary frameworks, no over-engineering. Readable over clever.
- Do not invent performance numbers. I will measure them myself.

## BUILD ORDER (give me ONE step at a time, then wait for me to say "next")
1. Maven multi-module skeleton + demo-backend + proxy core + RoundRobin.
2. TokenBucket + RateLimitFilter + tests.
3. WeightedRR, LeastConnections, ConsistentHash + tests.
4. BackendRegistry, active+passive health checks.
5. CircuitBreaker + retry + tests.
6. Metrics + admin API.
7. Load tester module.
8. SlidingWindowCounter.
9. README (architecture diagram in Mermaid, how to run, benchmark table with EMPTY cells for me to fill), and EC2 deployment notes with systemd unit files and -Xmx128m settings.

For each step: show the file tree, the full code of every new/changed file, how to run and verify it, and what to test manually. Ask me before changing any design decision.

## PROJECT DOCS (update at EVERY step)
- backend.md   : step-by-step log of what was built, every design choice and WHY, concurrency notes, how to verify.
- frontend.md  : there is no UI. It documents the client/ops-facing contract (endpoints, headers, status codes, curl examples) and is updated every step.
- Questions.md : interview questions grouped by area (architecture, concurrency, per-package, per-file, Spring Boot, testing, deployment, behavioural) with short answers.
- docs/design.md : Mermaid diagrams (architecture, HLD, LLD class diagrams, request flow, state machines). Update when design changes.
- Code level: SDE-1 / junior-backend level. Readable, no clever tricks, every concurrency decision has a one-line WHY comment.
- Git: one branch per build step (step-N-...), small commits, never commit to main directly after the initial commit.
```

## Docs + git workflow (is repo mein)

| File | Kaam |
| --- | --- |
| `backend.md` | Har step ka log: kya banaya, kyun, har design choice |
| `frontend.md` | UI nahi hai. Client/ops ka contract: endpoints, headers, status codes, curl examples |
| `Questions.md` | Interview questions (architecture, files, concurrency, Spring Boot 4 ...), answers ke saath |
| `docs/design.md` | Mermaid diagrams: architecture, HLD, LLD, flow, state machines |

Git: har build step ki apni branch (`step-1-...`, `step-2-...`). Pehle step ke baad har branch pichli branch se nikalti hai.

---

## Tip

AI se ek saath poora project mat banwana. Step 1 chalao, khud run karke dekho, phir "next" bolo. Aise tumhe code samajh bhi aayega, aur interview mein bata paoge ki kaise kaam karta hai. Bina samjhe code resume pe daalna sabse badi galti hogi.
