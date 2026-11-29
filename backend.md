# backend.md — build log, design choices and the WHY

This file is the running diary of the backend. Every step adds a section. If an interviewer asks
"why did you do X?", the answer should be written down here.

**Stack:** Java 21 · Spring Boot 4.2.0 (Spring Framework 7, Tomcat 11, Jakarta Servlet 6.1) · Maven multi-module · JUnit 5 + AssertJ.
**Rule:** no Spring Cloud Gateway / Resilience4j / Bucket4j / Redis / DB. Everything is hand-written and in memory.

## Global decisions (apply to every step)

| # | Decision | Why |
| --- | --- | --- |
| G1 | **Spring MVC + virtual threads** (`spring.threads.virtual.enabled=true`) instead of WebFlux | A gateway mostly *waits* on network I/O. Virtual threads make blocking code cheap, so I keep simple, readable, blocking code and still handle many concurrent requests. |
| G2 | **JDK `java.net.http.HttpClient`** for forwarding | Built in, supports timeouts, works well with virtual threads. No extra dependency. (`RestTemplate` is deprecated in Spring 7.1 anyway.) |
| G3 | **Records for DTOs/config** (`GatewayProperties`, `RequestContext`, `ProxyRequest`...) | Immutable by default, so safe to share between threads, and almost no boilerplate. No Lombok needed. |
| G4 | **Constructor injection only** | Dependencies are explicit and final; objects are easy to build in unit tests without Spring. |
| G5 | **State in memory, lock-free on the hot path** (`AtomicInteger`, `LongAdder`, `volatile`, immutable snapshots) | Every request touches this state. Locks would make requests queue behind each other. `synchronized` is used only for rare admin writes and each use has a comment. |
| G6 | **One feature = one package** (`proxy`, `lb`, `ratelimit`, `health`, `resilience`, `metrics`, `admin`, `config`) | Easy to find things and easy to explain the architecture. |
| G7 | **Git: one branch per step**, stacked (`step-2` starts from `step-1`) | Clean history; each step can be reviewed on its own. |
| G8 | **Base package `com.prabhakar`**, module `gateway` = `com.prabhakar.gateway`, `demo-backend` = `com.prabhakar.demobackend`, `load-tester` = `com.prabhakar.loadtest` | Matches the Initializr skeleton. |

### Spring Boot 4 differences I had to respect (vs the Boot 3 tutorials online)

- Web starter is **`spring-boot-starter-webmvc`** (not `spring-boot-starter-web`). MVC test support is **`spring-boot-starter-webmvc-test`**.
- Jackson 3 (`tools.jackson.*`). I never import Jackson directly; Spring converts records/maps to JSON for me.
- `RestTemplate`/`TestRestTemplate` are deprecated, so integration tests use the JDK `HttpClient` against a real random port.
- Boot 4 splits `spring-boot-autoconfigure` into many modules. `@SpringBootApplication` and `@ConfigurationProperties` still work as before.
- Forwarded-header properties were reorganised in 4.2 (`server.request.header.forwarded.*`). **Not relevant to us:** we do NOT use Spring's forwarded-header handling; the gateway sets `X-Forwarded-For` itself.

---

## Step 1 — Skeleton + demo backend + proxy core + Round Robin

**Branch:** `step-1-skeleton-proxy-roundrobin`

### What was built

```text
pom.xml                              parent POM (spring-boot-starter-parent 4.2.0), 3 modules
gateway/
  config/GatewayProperties           immutable config record bound from application.yml
  config/GatewayConfig               creates beans: HttpClient, BackendRegistry, LoadBalancerManager
  health/Backend                     one upstream server (id, url, weight, counters, state)
  health/BackendRegistry             thread-safe list of backends (immutable snapshot + volatile)
  health/HealthState                 HEALTHY / UNHEALTHY (health checks arrive in step 4)
  lb/LoadBalancer                    strategy interface
  lb/RoundRobinLoadBalancer          algorithm #1
  lb/LoadBalancerManager             holds all algorithms + the currently active one
  lb/RequestContext                  immutable info about the request (ip, api key, excluded backends)
  proxy/ProxyController              /api/** entry point (servlet -> records)
  proxy/ProxyService                 choose backend -> forward -> map errors to 502/503/504
  proxy/ProxyHeaders                 hop-by-hop header stripping
  proxy/ProxyException(+Handler)     gateway-generated errors -> JSON with status code
demo-backend/
  DemoBackendApplication             port from first CLI arg (default 8081)
  DemoController                     /health, /api/hello, /api/slow, /api/fail, /api/echo
load-tester/                         placeholder main class (real one in step 7)
```

### How a request flows (step 1)

1. Tomcat gives the request to a **virtual thread**.
2. `ProxyController` reads method, raw path+query, headers, body (max 1 MB) into a `ProxyRequest`.
3. `ProxyService` asks `LoadBalancerManager.current()` (round robin) for a backend. None eligible → **503**.
4. It builds a JDK `HttpRequest` (same method/path/query/body; hop-by-hop headers removed; adds `X-Forwarded-For`, `X-Request-Id`).
5. `activeConnections++` → `httpClient.send(...)` → `activeConnections--` in `finally`.
6. Timeout → **504**, any other IO error → **502**, otherwise the backend's status/headers/body are returned. The gateway adds `X-Request-Id` and `X-Backend-Id` response headers.

### Design choices and reasoning

**Why `BackendRegistry` uses `volatile List` + `synchronized` writes**
Reads happen on every request, writes (add/remove backend) almost never. A `volatile` reference to an *immutable* list gives every reader a consistent snapshot with zero locking. Writers copy the list, modify the copy, and swap it in; `synchronized` on the write methods only stops two admin calls from overwriting each other. (`CopyOnWriteArrayList` would also work, but then `size()` then `get(i)` in the load balancer can race with a removal; with an immutable snapshot the load balancer works on one list from start to end.)

**Why `Math.floorMod(counter.getAndIncrement(), size)` in round robin**
`AtomicInteger.getAndIncrement()` is lock-free, so threads never block each other. After ~2.1 billion requests the int overflows and becomes *negative*; `%` would then return a negative index and crash. `floorMod` always returns `0..size-1`. A unit test starts the counter near `Integer.MAX_VALUE` to prove it. Trade-off: if the backend list changes size, the rotation order shifts for one round. That is fine for round robin.

**Why `LoadBalancerManager` with a `volatile` active algorithm**
Strategy pattern: `ProxyService` only knows the `LoadBalancer` interface. The manager holds every algorithm in an `EnumMap`-style map and a `volatile` field says which one is active, so the admin API (step 6) can switch it at runtime with one write and no lock.

**Why `RequestContext` is a record with `excludedBackendIds`**
The interface in the spec is `choose(RequestContext)`. Retries (step 5) must avoid backends that already failed this request, and consistent hashing (step 3) needs the client key. Carrying that in one immutable object keeps the interface stable.

**Why bytes (full buffering) instead of streaming**
The request/response bodies are read fully into `byte[]`. That is simple, makes retries possible (body can be re-sent), and is fine for JSON API traffic. The cost is memory per request, so a body limit (`gateway.proxy.max-request-body`, default 1 MB, returns **413** above it) protects the `-Xmx128m` heap. Streaming would be the next improvement for large files.

**Why headers are filtered**
- *Hop-by-hop headers* (`Connection`, `Keep-Alive`, `Transfer-Encoding`, `Upgrade`, `TE`, `Trailer`, `Proxy-*`) describe one TCP connection, so a proxy must not pass them on (RFC 9110). Headers named inside `Connection: ...` are also hop-by-hop.
- `Host`, `Content-Length`, `Expect` are removed because the JDK `HttpClient` **refuses** to let you set them (it computes them). Without this the gateway would throw `IllegalArgumentException`.
- `Content-Length` is also removed from the *response*; the servlet container recomputes it from the body we write.

**Why `X-Request-Id` is reused only if it looks safe**
If the client sends a request id we keep it (useful for tracing across systems), but only if it matches `[A-Za-z0-9._-]{1,64}`. Otherwise a malicious value could inject odd characters into logs/headers. Else a random UUID is generated.

**Why the raw (still encoded) URI is forwarded**
`HttpServletRequest.getRequestURI()` is not decoded, so `a%20b` reaches the backend exactly as sent. Using the decoded path would break `%2F` or `+` semantics.

**Why `followRedirects(NEVER)`**
A gateway must return a backend's 3xx to the client unchanged. Following redirects itself would hide them and could leak requests to other hosts.

**Why `HTTP_1_1` for the client**
The JDK default tries an HTTP/2 cleartext upgrade (`Upgrade: h2c`). Not needed between gateway and backend, and one less thing to explain.

**Why `activeConnections` is incremented before the call and decremented in `finally`**
If an exception skipped the decrement, the counter would drift upwards forever and least-connections (step 3) would think a backend is busy. `finally` guarantees the decrement.

**Error mapping**
| Situation | Status |
| --- | --- |
| No eligible backend | 503 |
| Connect or request timeout (`HttpTimeoutException`) | 504 |
| Any other IO error (connection refused/reset) | 502 |
| Body bigger than limit | 413 |
| Request cannot be built (illegal header value, unsupported method) | 400 |

**Demo backend port handling**
`java -jar demo-backend.jar 8082` — first argument is the port, set as a *default property* (lowest priority). I first also had `server.port=8081` in `application.properties`; that **overrode the CLI value** and all three instances fought for 8081. Found while testing manually, fixed by removing the property. Lesson: `application.properties` beats default properties.

### Tests (all pass)

| Test | What it proves |
| --- | --- |
| `RoundRobinLoadBalancerTest` | order, even distribution (3000 calls → 1000 each), skips unhealthy, honours exclusions, empty when none, counter overflow |
| `ProxyHeadersTest` | hop-by-hop, `Connection`-listed, restricted and response headers are handled |
| `ProxyIntegrationTest` | real gateway + 2 stub backends: alternation, method/path/query/body preserved, `X-Forwarded-For` + `X-Request-Id` added, backend status passthrough, client request id kept |
| `ProxyErrorMappingIntegrationTest` | connection refused → 502, slow backend → 504 |
| `NoBackendIntegrationTest` | no backends → 503 |
| `DemoControllerTest` | demo endpoints |

### How to run (Windows PowerShell)

```powershell
.\mvnw.cmd clean verify                       # build + all tests
java -jar demo-backend\target\demo-backend-0.0.1-SNAPSHOT.jar 8081   # repeat with 8082, 8083 (separate terminals)
java -Xmx128m -jar gateway\target\gateway-0.0.1-SNAPSHOT.jar
curl.exe http://localhost:8080/api/hello      # run several times: backend id rotates 8081 -> 8082 -> 8083
```

### Known limitations (fixed in later steps)

- A dead backend is still chosen and returns 502 → health checks (step 4), circuit breaker (step 5).
- No metrics/admin API yet (step 6).
- On Windows, `Start-Process java` returns the PID of a launcher shim, not the JVM; stop real JVMs by finding the child PID (`Get-CimInstance Win32_Process`).

---

## Step 2 — TokenBucket rate limiter + RateLimitFilter + tests

**Branch:** `step-2-ratelimit-tokenbucket` (created from step 1)

### What was built

```text
common/TimeSource, SystemTimeSource      injectable clock (nanoTime + currentTimeMillis)
ratelimit/RateLimiter                    strategy interface: tryAcquire(key), removeIdleKeys(), trackedKeys()
ratelimit/RateLimitResult                allowed, limit, remaining, retryAfterSeconds
ratelimit/TokenBucketRateLimiter         lock-free token bucket (CAS on immutable state)
ratelimit/RateLimitSettings + Algorithm  the numbers + enum (admin API changes these in step 6)
ratelimit/RateLimitManager               holds the active limiter (volatile), reconfigure() at runtime
ratelimit/RateLimitFilter                servlet filter in front of /api/**: 429 + headers
ratelimit/RateLimitCleanupTask           scheduled thread that deletes idle keys
config/GatewayProperties                 + gateway.rate-limit.* (enabled, algorithm, token-bucket, cleanup-interval)
test: ManualTimeSource                   fake clock, moved by hand
```

### How token bucket works (say this in an interview)

Each key (API key or IP) has a bucket with at most `capacity` tokens. Every request removes 1 token.
Tokens come back at `refillPerSecond`. Empty bucket → reject (429). So a client may **burst** up to
`capacity` requests at once, but over time only `refillPerSecond` requests per second.

**Lazy refill:** there is no timer adding tokens. When a request arrives we compute
`tokens = min(capacity, oldTokens + secondsSinceLastRefill * refillPerSecond)`. Zero cost for idle keys, no background thread.

### Design choices and reasoning

**Lock-free with CAS on an immutable state**
The bucket state is `record BucketState(double tokens, long lastRefillNanos)` inside an `AtomicReference`.
To take a token: read state → compute new state → `compareAndSet(old, new)`. If another thread won, retry with fresh state.
Why not `synchronized`? Every request from a key would queue behind each other. Why immutable state? Two fields (`tokens`, `lastRefill`) must change together; with an immutable object one CAS swaps both atomically (two separate atomics could be seen half-updated). A new object per change also avoids the ABA problem.

**Rejected requests do not write**
When there are < 1 token we just return rejected without touching the state. Cheaper, and under attack (many rejected requests) there is no CAS contention at all. The partial token count is not lost because `lastRefillNanos` stays unchanged.

**`System.nanoTime()` (through `TimeSource`), not `currentTimeMillis()`**
`nanoTime` is monotonic: never jumps when the system clock is changed (NTP, daylight saving). Rate math must never see negative elapsed time. We also guard with `Math.max(0, ...)`.

**`TimeSource` interface**
The spec says to inject a clock everywhere time is used. Tests use `ManualTimeSource` and call `advanceSeconds(2)`. No `Thread.sleep`, no flaky tests. Only `nanoTime` is used by the limiter; `currentTimeMillis` is there for later steps (sliding window, metrics).

**Idle key cleanup: "a full bucket == a new bucket"**
A bucket that has refilled to capacity carries no information, so we can delete it safely and the next request recreates it full. That gives a precise rule for "idle" without storing last-access timestamps. `computeIfPresent` does check+remove atomically for that map entry. Accepted tiny race (documented in code): a thread that fetched the bucket just before removal may spend one token on the deleted object.

**Cleanup runs on its own daemon thread (`ScheduledExecutorService`)**
`@Scheduled` needs extra config/format handling for durations; an explicit executor is 10 lines, obvious to read, shut down in `destroy()`, and is the same pattern used for the health checker (step 4). The task body is wrapped in `try/catch` because an exception in a scheduled task silently cancels all future runs.

**Why a servlet `Filter` (extends `OncePerRequestFilter`)**
It runs before Spring MVC, so a rejected request never reads the body, picks a backend or opens a connection. `OncePerRequestFilter` guarantees one run per request. `shouldNotFilter` limits it to `/api/**` so admin endpoints are never rate limited. `@Order(HIGHEST_PRECEDENCE + 20)` leaves room for filters that must run before it (admin key check, metrics).

**Key = API key else client IP, with a prefix (`key:` / `ip:`)**
Without prefixes an API key whose text equals someone's IP would share their bucket. The IP is `getRemoteAddr()` (the TCP peer) because `X-Forwarded-For` can be forged by the client.
Known weakness (documented honestly): the API key is not validated, so an attacker can send a new random `X-API-Key` each time to get a fresh bucket. In production keys are validated against a store first; or limit by IP in addition.

**Headers**
Both allowed and rejected responses carry `X-RateLimit-Limit` and `X-RateLimit-Remaining`. Rejected responses add `Retry-After` (whole seconds, at least 1) and a small JSON body. `Retry-After = ceil((1 - tokens) / refillPerSecond)`.

**`RateLimitManager` (volatile `Active(limiter, settings)`)**
Same idea as `LoadBalancerManager`: one volatile reference lets the admin API (step 6) swap algorithm/limits at runtime. Limiter and settings are in one record so they are swapped together. Switching resets counters (simple, acceptable for an admin action).

### Tests

| Test | What it proves |
| --- | --- |
| `TokenBucketRateLimiterTest` (9) | burst then reject, remaining count, retry-after, refill over time, partial refill remembered, never above capacity, keys independent, only idle keys removed, invalid config rejected |
| `TokenBucketConcurrencyTest` (2) | **100 threads × 1000 attempts**. Frozen time: allowed == capacity exactly (no lost updates). Real time: allowed <= capacity + refill × elapsed |
| `RateLimitIntegrationTest` (3) | real HTTP: 4th request → 429 + headers, rejected request never reaches the backend, separate buckets per API key, IP fallback |

### Config

```yaml
gateway:
  rate-limit:
    enabled: true
    algorithm: TOKEN_BUCKET
    token-bucket: { capacity: 100, refill-per-second: 50 }
    cleanup-interval: 60s
```

### Known limitations

- Per gateway instance (not shared). Distributed fix: Redis + Lua script for atomic check-and-decrement.
- Unvalidated API keys can be rotated to dodge the limit (see above).
- Sliding window algorithm arrives in step 8.

## Step 3 — Weighted RR, Least Connections, Consistent Hash + tests

**Branch:** `step-3-lb-algorithms` (created from step 2)

### What was built

```text
lb/WeightedRoundRobinLoadBalancer   smooth weighted RR (nginx algorithm)
lb/LeastConnectionsLoadBalancer     fewest in-flight requests, ties rotated
lb/ConsistentHashLoadBalancer       TreeMap ring + virtual nodes, key = API key else client IP
lb/LoadBalancingAlgorithm           + WEIGHTED_ROUND_ROBIN, LEAST_CONNECTIONS, CONSISTENT_HASH
config                              gateway.load-balancing.virtual-nodes (default 100); all 4 strategies registered in GatewayConfig
```

### Which algorithm for which situation

| Algorithm | Use when | Weakness |
| --- | --- | --- |
| Round robin | equal backends, similar requests | ignores load and capacity |
| Weighted RR | backends of different size | ignores current load |
| Least connections | request durations vary a lot | needs accurate in-flight counts; reads are slightly stale |
| Consistent hash | want stickiness (cache locality, sessions) without a session store | uneven load if keys are skewed; a hot key hits one backend |

### Design choices and reasoning

**Smooth weighted round robin (nginx algorithm) and why `synchronized`**
Each backend has a "current weight". Per pick: add every backend's weight to its current weight, choose the highest, subtract the total weight from the winner. With weights 5,1,1 this yields `A A B A C A A` (spread out) instead of `A A A A A B C` (burst). One pick must update the current weight of **all** backends as one step; that cannot be done with separate atomics, so a `synchronized` block guards a small `HashMap`. It is justified (and commented in code): the critical section is a tiny loop with no I/O, so it is microseconds compared with the proxied call. A lock-free alternative is CAS on an immutable `Map`, at the cost of allocating a map per request.
Stale entries (removed/unhealthy backends) are dropped on each pick so a returning backend does not carry a distorted old weight.

**Least connections: why no lock, and the honest race**
We scan `backend.activeConnections().get()` and take the minimum. Counters change while we scan, so the result can be slightly stale and two simultaneous requests can pick the same backend. That is harmless (next pick corrects it) and avoids a global lock. The counter itself is a correct `AtomicInteger` (+1 before forwarding, -1 in `finally` in `ProxyService`), so it never drifts. Tie-break: an `AtomicInteger` rotation among the equally-least-loaded backends, otherwise an idle system would send everything to backend #1. Stronger alternative if needed: "power of two choices" (sample two random backends, take the less loaded).

**Consistent hashing details**
- The ring is a `TreeMap<Long, Backend>`; `tailMap(position)` walks clockwise, `headMap` handles wrap-around.
- **Virtual nodes** (100 per backend, configurable): with only one point per backend the circle is cut very unevenly; many points per backend average out so each owns about an equal share, and a removed backend's load spreads over *all* the others instead of dumping on one neighbour.
- **Ring is built from ALL registered backends; unhealthy/excluded ones are skipped while walking.** So a sick backend's keys move to the next clockwise backend, every other key stays put, and its keys come back when it recovers (tested).
- **Rebuild only when the backend list changes.** `registry.all()` returns a new immutable list object on every add/remove, so `ring.source() == registry.all()` is a cheap reference check. The ring is immutable and held in a `volatile` field; if two threads rebuild at once they build identical rings, so no lock is needed.
- **Points are named by backend URL, not by generated id**, so the same server keeps the same positions after remove/re-add or restart.
- **Hash function:** 64-bit FNV-1a + a murmur3-style finalizer. `String.hashCode()` is 32-bit and gives clustered values for similar strings (`url#1`, `url#2`), which would clump a backend's virtual nodes together. We avoid MD5/SHA (no need for crypto, and security scanners flag them) and avoid a dependency (Guava). The key is `ctx.clientKey()`: API key if present, else IP.
- Weights are not used by consistent hashing (would multiply virtual nodes by weight; left as an extension).

**`LoadBalancerManager` now holds 4 strategies** in an enum map; switching is one volatile write (the admin endpoint arrives in step 6).

### Tests

| Test | What it proves |
| --- | --- |
| `WeightedRoundRobinLoadBalancerTest` | exact nginx sequence for 5,1,1; shares match weights over 1000 picks; equal weights == RR; unhealthy skipped and recovered cleanly |
| `LeastConnectionsLoadBalancerTest` | picks minimum, follows changing load, ties spread evenly, ignores unhealthy/excluded |
| `ConsistentHashLoadBalancerTest` (9) | same key → same backend; IP fallback; even spread; **adding a node moves keys only to the new node and about 1/N of them (<40% asserted)**; removing moves only that node's keys; unhealthy keys fail over and come back; retry exclusion |
| `LoadBalancerManagerTest` | runtime switching, rejects unregistered algorithm |
| `ConsistentHashIntegrationTest` | real HTTP: same API key always reaches the same stub |
| `LeastConnectionsIntegrationTest` | real HTTP: while backend SLOW has one request in flight all new requests go to FAST; SLOW's counter returns to 0 (`finally` works) |

### Config

```yaml
gateway:
  load-balancing:
    algorithm: CONSISTENT_HASH   # ROUND_ROBIN | WEIGHTED_ROUND_ROBIN | LEAST_CONNECTIONS | CONSISTENT_HASH
    virtual-nodes: 100
```

### Known limitations

- Weighted least connections / weighted consistent hash not implemented.
- Algorithm can only be changed in config until the admin API (step 6).

## Step 4 — BackendRegistry hardening, active + passive health checks

**Branch:** `step-4-health-checks` (created from step 3)

### What was built

```text
health/Backend               + injectable TimeSource, passive ejection (eject/clearEjection/isEjected),
                               consecutiveFailures, totalFailures; isAvailable() = state HEALTHY and not ejected
health/BackendRegistry       + TimeSource constructor (passes it to every Backend)
health/PassiveHealthPolicy   N consecutive proxied failures -> eject for a while
health/HealthProbe           interface: isHealthy(backend)   (fakeable in tests)
health/HttpHealthProbe       GET {url}/health, 2xx within timeout = healthy
health/HealthChecker         scheduled rounds; K failures -> UNHEALTHY, M successes -> HEALTHY
proxy/ProxyService           reports every outcome to PassiveHealthPolicy (IO error, timeout, 5xx = failure)
config                       gateway.health.active.* and gateway.health.passive.*
scripts/run-local.ps1, stop-local.ps1   start/stop 3 demo backends + gateway on Windows
test resources/application.properties   turns background pings off in tests unless a test enables them
```

### Two kinds of health checking (say both in an interview)

| | Active | Passive |
| --- | --- | --- |
| What | gateway pings `GET /health` every N s | gateway watches real proxied requests |
| Detects | a dead backend even when no traffic flows; also detects **recovery** | failures immediately (first requests after a crash), no extra traffic |
| Weakness | up to K × interval seconds to notice | needs real requests to fail first (some users see errors); cannot detect recovery by itself |
| Action | state HEALTHY ↔ UNHEALTHY with hysteresis (K, M) | eject for a fixed time, then give it another chance |

Together: passive reacts in 3 requests, active confirms and brings the backend back.

### Design choices and reasoning

**Hysteresis (K failures down, M successes up)**
One lost ping must not flip a backend (flapping). Going down needs K=3 failures in a row, coming up needs M=2 successes in a row. A good result resets the failure streak and vice versa.

**Streaks live in `HealthChecker`, not in `Backend`; plain `HashMap`, no locks**
Only the single health-check thread reads/writes them (`scheduleWithFixedDelay` never overlaps rounds), so no synchronisation is needed. The map is pruned of removed backends each round so it cannot grow forever. Documented in a comment.

**Probes run in parallel on virtual threads**
If three backends are dead and each ping takes the full 1 s timeout, a sequential loop would take 3 s per round; parallel it takes ~1 s. `Executors.newVirtualThreadPerTaskExecutor()` makes this trivial (try-with-resources waits for all tasks). A probe that throws is treated as failed.

**`HealthProbe` interface**
Real HTTP in production, a lambda in unit tests. `HealthChecker.runOnce()` is public so tests drive rounds by hand: no sleeping, no flakiness (`HealthCheckerTest`).

**Passive ejection with a time deadline, not a state flag**
`Backend.ejectedUntilNanos` (volatile). `isEjected()` is `now - until < 0`: automatic expiry, no timer thread to forget, and the subtraction form is wrap-around safe for `nanoTime`. The clock comes from the injected `TimeSource`, so tests move time with `ManualTimeSource`.

**Probation after ejection**
The failure streak is not reset when ejecting. After the ejection time ends, the very next failure ejects again immediately; the first success clears the streak. So a still-dead backend costs one user request per ejection period instead of three.

**What counts as a passive failure: IO error, timeout, or HTTP 5xx**
Honest trade-off: counting 5xx means a backend with one buggy route could be ejected as a whole. A stricter variant counts only connection failures/timeouts. I chose "5xx counts" because it matches "requests fail" and the circuit breaker (step 5) uses the same definition. 4xx never counts (client's mistake).

**Active recovery clears passive ejection**
Fresh proof that `/health` works overrides an old ejection (`clearEjection()`).

**New backends start HEALTHY (optimistic)**
An admin-added backend is usable immediately; if it is broken, passive/active checks remove it quickly. Starting UNHEALTHY would delay a good backend by M × interval.

**Two reasons for unavailability, both folded into `Backend.isAvailable()`**
Load balancers just call `isAvailable()` (via `registry.eligible`). They do not know why a backend is out. Step 5 adds the circuit breaker to the same method.

**`BackendRegistry` convenience constructor**
`new BackendRegistry()` uses the real clock and exists so tests that do not care about time stay short. Production wiring passes the shared `TimeSource` bean.

### Tests

| Test | What it proves |
| --- | --- |
| `PassiveHealthPolicyTest` (7) | 2 failures ok, 3 eject, success resets streak, expiry returns backend, probation re-ejects at once, failure metrics |
| `HealthCheckerTest` (9) | K-in-a-row to go down, streak reset by good ping, M-in-a-row to recover, failure while recovering restarts streak, recovery clears ejection, throwing probe = failure, new backends checked |
| `BackendRegistryTest` (7) | ids unique, order, URL validation, immutable snapshot, eligible filter, **200 concurrent adds lose nothing** |
| `HttpHealthProbeTest` (4) | 200 → healthy; 500, slow, nothing listening → unhealthy |
| `ActiveHealthIntegrationTest` | real pings: kill B → traffic only to A; kill A → **503**; restart A → traffic returns |
| `PassiveHealthIntegrationTest` | backend returning 500 three times in a row is ejected, then all traffic goes to the good one |

Manual check (real processes): killed the 8082 demo backend while traffic flowed → a few 502s, log line `Ejecting backend-2 ... after 3 consecutive failures`, then `UNHEALTHY after 3 failed health checks`, all 200s; restarted it → `HEALTHY again` and round robin included it again.

### Config

```yaml
gateway:
  health:
    active:  { enabled: true, interval: 5s, timeout: 1s, path: /health, unhealthy-threshold: 3, healthy-threshold: 2 }
    passive: { consecutive-failures: 3, ejection-time: 30s }
```

### Known limitations

- Ejection time is constant (no exponential growth for repeat offenders).
- Active check only looks at the HTTP status of `/health`, not at body or latency.
- Failed request is not retried yet (step 5), so the user whose request hit the dying backend sees the error.

## Step 5 — Circuit breaker (own implementation) + retry with backoff and jitter

**Branch:** `step-5-circuit-breaker-retry` (created from step 4)

### What was built

```text
resilience/CircuitBreakerSettings  window, min calls, failure %, open duration, probes (validated record)
resilience/CircuitBreaker          CLOSED / OPEN / HALF_OPEN state machine, one per backend
resilience/RetryPolicy             idempotent-only, max attempts, exponential backoff + full jitter
health/Backend                     owns a CircuitBreaker; isAvailable() also requires circuit.allowsTraffic()
health/BackendRegistry             creates one breaker per backend from the shared settings
proxy/ProxyService                 retry loop: choose -> build -> permission -> attempt -> report -> maybe retry
proxy/ProxyController              + X-Gateway-Attempts response header
config                             gateway.resilience.circuit-breaker.* and gateway.resilience.retry.*
```

### How the circuit breaker works (say this in an interview)

```text
CLOSED  --(failure rate >= X% of last N calls, at least M calls)-->  OPEN
OPEN    --(open duration has passed; first caller starts probing)-->  HALF_OPEN
HALF_OPEN --(all K probes succeeded)--> CLOSED        --(any probe failed)--> OPEN (cooldown restarts)
```

- **CLOSED**: normal traffic. A ring buffer remembers the last N results. When at least `minimum-calls` are in the window and the failure percentage reaches the threshold, the circuit opens.
- **OPEN**: calls are refused immediately (no waiting on a dead backend). The load balancer does not even pick the backend (`allowsTraffic()` is false). If every backend is open, the client gets 503 at once.
- **HALF_OPEN**: only `half-open-probes` real requests are let through as a test (default 3). If they all succeed the circuit closes and the window is cleared; if any fails it re-opens for another full open duration. Limiting probes protects a recovering backend from a flood.

### Design choices and reasoning

**Failure rate over a count-based window, not "N consecutive failures"**
Passive health ejection already handles "3 in a row". The breaker catches a *flaky* backend (for example `/api/fail?rate=0.5`) that alternates success and failure and would never produce 3 failures in a row. It needs `minimum-calls` before judging, so one early failure cannot open it (1 of 1 = 100%).

**`synchronized` in the circuit breaker (and why it is OK)**
A transition changes several fields together (state, window, counters). Atomics cannot update that as one step. The block is a few arithmetic operations with no I/O, and each backend has its own breaker, so contention is tiny. This is a documented, deliberate exception to "no locks on the hot path". The token bucket is lock-free because its state fits in ONE immutable object; the breaker's does not (a ring buffer plus counters).

**`allowsTraffic()` is lock-free (volatile reads)**
Every request asks every backend "are you available?" while load balancing. That must not take a lock. `state`, `openedAtNanos` and `probesIssued` are `volatile` and written under the lock; a slightly stale read is harmless because `tryAcquirePermission()` re-checks under the lock.

**Two-step protocol: peek, then acquire**
The load balancer only *peeks* (`allowsTraffic`). `ProxyService` then calls `tryAcquirePermission()` which really reserves a probe slot. If many requests peek at the same moment and only 3 probe slots exist, the others get `false` and are re-routed to other backends (`denied` set), and that does not count as a retry attempt.

**Lazy OPEN → HALF_OPEN transition (no timer thread)**
The first caller after the cooldown performs the transition inside `tryAcquirePermission()`. No scheduler to manage, and it is deterministic with an injected `TimeSource`.

**Every permission must be answered**
After `tryAcquirePermission()` returns true, exactly one of `recordSuccess()`/`recordFailure()` must follow, otherwise a probe slot would be lost and the circuit would be stuck HALF_OPEN. `ProxyService.attempt` guarantees this for IO errors, timeouts, 5xx, success and thread interruption (interruption is recorded as a failure, conservatively).

**Known simplification: late results**
A call that started while CLOSED may finish after the circuit opened. In OPEN such results are ignored. In HALF_OPEN a late result from before is counted as a probe result (Resilience4j tracks permits to avoid this). Documented, rare, and does not break safety.

**Same definition of failure everywhere:** IO error, timeout, or HTTP 5xx. 4xx is the caller's mistake and counts as success for the breaker.

**Retry rules (`RetryPolicy`)**
- Only idempotent methods: GET, HEAD, PUT, DELETE. POST/PATCH are never retried (a retry could create two orders).
- Retry when the attempt failed (IO error, timeout, 5xx) and attempts < `max-attempts` (default 3 total tries).
- **Different backend if possible:** the retry excludes backends already tried (`RequestContext.excludedBackendIds`). If no other backend is available it falls back to a backend already tried (if its circuit allows).
- **Exponential backoff with full jitter:** the wait limit is `initial * multiplier^(n-1)` capped at `max-backoff`; the actual wait is a random value in `[0, limit]`. Jitter spreads retries in time so that many clients that failed together do not hit the recovering backend as one wave (thundering herd).
- `ThreadLocalRandom` is looked up on every call (it must be used from the calling thread) and avoids a shared lock; the random source is injectable so tests are predictable.
- Sleeping happens with `Thread.sleep` on a virtual thread, which is cheap. Interruption stops retrying.
- When retries are used up the last answer is returned: a 5xx is passed through, an IO error becomes 502/504.

**Interaction of the three protections**
Passive ejection (3 in a row, 30 s) reacts fastest. The breaker (rate over a window) catches flaky backends and fails fast. Active checks bring a backend back. All three are folded into `Backend.isAvailable()`.

**`X-Gateway-Attempts` header**
Shows how many tries a request needed. Great for demos and for tests (asserted in `RetryIntegrationTest`).

### Tests

| Test | What it proves |
| --- | --- |
| `CircuitBreakerTest` (14, fake clock) | closed by default; no judgement before min calls; opens at the threshold; window slides (old failures forgotten); stays open until duration passes; first call after cooldown is HALF_OPEN; only K probes allowed; all probes succeed → CLOSED with a clean window; failed probe → OPEN and cooldown restarts; late results ignored while OPEN; **100 threads race for probes, exactly K granted**; settings validation |
| `RetryPolicyTest` (8) | idempotent only, max attempts, doubling + cap, random within [0, limit], jitter varies, injectable random, zero backoff |
| `RetryIntegrationTest` | GET retried until success (3 attempts, 3 backend hits), gives up after max attempts and passes the 5xx through, POST never retried, PUT/DELETE retried |
| `RetryOnDifferentBackendIntegrationTest` | clients always get 200 from the good backend although the other always fails; attempts add up to total hits |
| `CircuitBreakerIntegrationTest` | real HTTP: 2 failures open the circuit → next request is a 503 that does **not** reach the backend → backend heals → after the open duration one probe closes the circuit |

### Config

```yaml
gateway:
  resilience:
    circuit-breaker: { window-size: 10, minimum-calls: 5, failure-rate-percent: 50, open-duration: 10s, half-open-probes: 3 }
    retry: { max-attempts: 3, initial-backoff: 50ms, multiplier: 2.0, max-backoff: 1s }
```

### Existing tests adjusted

`PassiveHealthIntegrationTest` and `ProxyErrorMappingIntegrationTest` now use POST: GET would be retried on the other backend and hide the failure they want to observe. That change is itself evidence that retries work.

### Found by manual testing: a guard against ejecting the whole fleet

Running the real stack with `/api/fail?rate=0.5` showed that retries multiply the number of failures the passive policy sees, so within a few requests **all three** backends were ejected and every client got 503 for 30 s: a partial problem became a total outage. Fix (same idea as Envoy's `max_ejection_percent`): `PassiveHealthPolicy` now takes the registry and `gateway.health.passive.max-ejection-percent` (default 50) and refuses to eject a backend if that would put more than that share of the fleet out. With 3 backends at most 1 can be ejected; a lone backend is never ejected. Covered by two new tests in `PassiveHealthPolicyTest`. The circuit breaker is intentionally NOT capped: when every circuit is open, failing fast with 503 is the designed behaviour.

### Known limitations

- Retry budget (limit total retries to avoid retry storms across many requests) is not implemented. Mention it as the next improvement.
- Timeouts are retried like other failures, so a slow backend can triple the latency (3 × request timeout) for a GET.
- No per-route breaker, only per backend.

## Step 6 — Metrics + Admin API

**Branch:** `step-6-metrics-admin` (created from step 5)

### What was built

```text
metrics/LatencyHistogram     fixed buckets of LongAdder; p50/p95/p99 from bucket counts
metrics/RecentRate           requests/second over the last 10 seconds (slot-per-second ring)
metrics/MetricsRegistry      total, status-code counts, 429 count, histogram, rate, uptime
metrics/MetricsSnapshot      read-only view for JSON
metrics/MetricsFilter        servlet filter around /api/**: measures latency + final status (order +10, before rate limiter)
admin/AdminKeyFilter         X-Admin-Key check for /admin/** (constant-time compare; empty key = API disabled)
admin/AdminController        GET/POST/DELETE backends, GET metrics, GET config, PUT lb, PUT ratelimit
admin/AdminExceptionHandler  bad input -> 400 JSON (scoped to AdminController only)
admin/AdminDtos              request/response records
config                       gateway.admin.api-key (dev default "dev-admin-key")
```

### Design choices and reasoning

**Latency histogram instead of a ring buffer (the choice asked for in the spec)**
Counting requests per fixed latency bucket (<=1 ms, 2, 5, 10, 25, 50, 75, 100, 150, 200, 300, 500, 750, 1000, 2000, 5000, 10000, overflow) means recording is one `LongAdder.increment()` (lock-free, constant time), memory is fixed forever, and reading a percentile never sorts or blocks writers. The price is precision: a reported p99 is the *upper bound of the bucket* ("99% of requests took at most 100 ms"). A ring buffer of the last N latencies is exact, but needs a lock (or careful atomics) to write, a sort to read, and only covers the latest N requests. The load tester (step 7) measures exact latencies client-side, so the server histogram only needs to be a cheap gauge. Overflow bucket reports the largest bound ("at least this slow"). Documented in the class comment.

**Percentile maths**
`rank = ceil(p/100 * total)`; walk the buckets accumulating counts until `seen >= rank`; return that bucket's upper bound. Counters are read once while writers continue, so a read is a close approximation (fine for monitoring).

**Requests per second over 10 s: slot-per-second ring (`RecentRate`)**
Ten slots, `slot = epochSecond % 10`, each remembering which second it holds. The first writer in a new second wins a CAS and clears the slot; everyone then increments. No thread, no lock. Known tiny error: an increment landing between the CAS and the clear can be lost, and the current (partial) second is included in the average, so it slightly under-reports while traffic is ramping. Documented: it is a gauge.

**Where metrics are recorded: a servlet filter, not inside `ProxyService`**
A filter wrapping `/api/**` sees *every* outcome: normal answers, 429s from the rate limiter, gateway errors (502/503/504) and unhandled exceptions (counted as 500 through `try/finally`). Putting it before the rate limiter (`@Order` +10 vs +20) is what makes 429s countable. Latency uses the injected `TimeSource.nanoTime()`.

**Per-backend stats are not duplicated in the registry**
Each `Backend` already owns its counters (`LongAdder` requests/failures, `AtomicInteger` active connections) and exposes its states, so `/admin/metrics` just reads them. One source of truth.

**Admin security**
- Static key from config in `X-Admin-Key`. The check uses `MessageDigest.isEqual` (constant time) so response time does not leak how many leading characters were right (`String.equals` stops at the first difference).
- 401 if missing/wrong. **Empty configured key = admin API disabled (403)**: fail closed instead of silently open when someone forgets to configure it.
- Dev default `dev-admin-key` is in `application.yml` with a loud comment; override it with `GATEWAY_ADMIN_APIKEY` anywhere real. A static key over plain HTTP can be sniffed, so production also needs a network restriction (security group) and ideally TLS.
- The filter runs before rate limiting and only for `/admin/**`; admin is not rate limited (an operator must be able to act during an overload).

**Runtime changes are one volatile swap each**
- `PUT /admin/lb` → `LoadBalancerManager.switchTo` (volatile write).
- `PUT /admin/ratelimit` → `RateLimitManager.reconfigure` builds and validates a NEW limiter first, then publishes it; an invalid request (e.g. capacity 0) throws and leaves the old limiter untouched. Fields are optional; missing ones keep their current value. Counters reset on change (documented, simple).
- `POST /admin/backends` → `BackendRegistry.add` (validation lives there). `DELETE` removes it; in-flight requests on that backend finish normally.

**Controller stays thin**
Only maps HTTP to the existing managers and DTO records. Validation errors are `IllegalArgumentException` from the domain classes, mapped to 400 by an advice scoped to `AdminController` (so it cannot change the behaviour of the proxy). Unknown enum values and bad JSON give 400 too (`HttpMessageNotReadableException`).

**Spring Boot 4 note:** JSON uses Jackson 3 automatically; records (even package-private ones in `AdminDtos`) serialise and deserialise with no extra configuration or Jackson imports.

### Tests

| Test | What it proves |
| --- | --- |
| `LatencyHistogramTest` (6) | empty = 0, percentiles are bucket bounds, boundary value, overflow bucket, sub-ms values, **100 threads x 1000 records lose nothing** |
| `MetricsRegistryTest` (5, fake clock) | totals, status codes, 429 count, percentiles, req/s average over 10 s, old traffic leaves the window, uptime |
| `AdminApiIntegrationTest` (8, real HTTP) | 401 without/with wrong key (also a near-miss key), proxy needs no admin key, backend listing fields, add+remove at runtime (404 on second delete), invalid input = 400, LB switch + invalid algorithm ignored, rate limit PUT takes effect (3rd request 429) and invalid PUT is ignored, metrics count 429s / totals / percentiles / per-backend stats |
| `AdminDisabledIntegrationTest` | empty key = 403 for everyone |

Sample of real output from a local run (30 requests through 3 demo backends; values are whatever that run produced, not a benchmark):

```json
{"gateway":{"uptimeSeconds":9,"totalRequests":30,"requestsPerSecond":3.0,"statusCodes":{"200":30},"rateLimited":0,
 "latencyMs":{"count":30,"p50":25,"p95":50,"p99":200}},
 "backends":[{"id":"backend-1","url":"http://localhost:8081","weight":1,"health":"HEALTHY","ejected":false,"circuit":"CLOSED",
   "available":true,"activeConnections":0,"totalRequests":10,"totalFailures":0,"consecutiveFailures":0}, ...]}
```

### Known limitations

- Changes made through the admin API are in memory only; they are lost on restart (config file is the source at startup).
- Metrics are process-local and not exported to Prometheus; no per-route breakdown.
- Admin auth is a single shared key (no users, roles or key rotation).

## Step 7 — Load tester module

**Branch:** `step-7-load-tester` (created from step 6)

### What was built

```text
load-tester/ (plain Java 21, no Spring, only JUnit for tests)
  LoadTester         main(): parse args, run, print table; exit code 2 + usage on bad arguments
  LoadTestConfig     record: url, concurrency, duration (30 | 30s | 2m), optional api key; parse() + validation
  LoadTestRunner     N virtual threads, each loops "send GET, record outcome" until the deadline
  LoadTestResult     counts per category + sorted 2xx latencies; total(), errors(), requestsPerSecond()
  Percentiles        nearest-rank percentile on a sorted array
  ReportFormatter    the printed table
pom: maven-jar-plugin sets Main-Class, so "java -jar" works (no fat jar needed: JDK classes only)
```

### Design choices and reasoning

**Virtual threads, one per simulated client**
Each client sends a request, waits for the response, sends the next: it spends nearly all its time blocked on I/O. Virtual threads make hundreds or thousands of such blocked clients cheap, and the code stays a simple loop (no async callbacks). `Executors.newVirtualThreadPerTaskExecutor()` in try-with-resources waits for all workers.

**Closed-loop load model (what it does and does not measure)**
Each worker waits for its response before sending the next request, so the offered load adapts to how fast the system answers. That measures *maximum sustainable throughput at a given concurrency* well. It underestimates tail latency when a server stalls ("coordinated omission"): while a worker waits on a stalled request it is not sending the requests that would also have been delayed. An open-loop tester (fixed arrival rate) avoids that. I mention this limitation in the README rather than hide it.

**No shared mutable state between workers**
Each worker owns a `WorkerStats` object (plain `long` counters and a growable `long[]` of latencies). Only that worker's thread touches it, so there are no atomics or locks that could slow the load generator itself, and nothing to contend on. The main thread merges the stats after `Future.get()` (which gives the happens-before ordering that makes the plain fields visible). Latencies are merged and sorted once at the end.

**Exact percentiles (nearest rank), not a histogram**
The client can afford to keep every latency (8 bytes per successful request; 3 million requests is about 24 MB), so p50/p95/p99 are exact. Nearest-rank: the value at position `ceil(p/100 * n)` of the sorted array. This complements the gateway's bucketed server-side percentiles (step 6).

**Latency is reported for 2xx responses only**
429s are rejected instantly and 5xx/connection errors may be instantly fast or very slow; mixing them in would make the percentiles meaningless (for example a rate-limit test would show absurdly low latency). The table says "(2xx only)" explicitly.

**Result categories**
2xx success · 429 rate limited · other 4xx · 5xx · no response (connection refused/reset/timeout). *Errors* = 5xx + no response. 429 is deliberately **not** an error: it is the gateway doing its job. Good for the benchmark "how many requests did the rate limiter correctly block".

**Measured duration, not requested duration**
Workers stop starting new requests at the deadline, but requests already in flight finish, so the measured time is slightly longer than requested. Requests/sec uses the measured time (`total / elapsed`), which is the honest number.

**Shared `HttpClient`, HTTP/1.1, no redirects**
`HttpClient` is thread-safe and pools connections, so one instance serves all workers. The `HttpRequest` is immutable and shared too. HTTP/1.1 matches what the gateway uses to its backends and avoids h2c upgrade effects.

**Small, dependency-free module**
Only JDK classes at runtime, JUnit for tests. Argument parsing is hand-written (3 positional arguments) instead of pulling in a CLI library.

### How to use

```powershell
.\mvnw.cmd clean package -DskipTests
.\scripts\run-local.ps1                                    # backends + gateway
java -jar load-tester\target\load-tester-0.0.1-SNAPSHOT.jar http://localhost:8080/api/hello 50 30s
java -jar load-tester\target\load-tester-0.0.1-SNAPSHOT.jar http://localhost:8080/api/hello 50 30s my-api-key
```

Tip for throughput tests: the default rate limit is 50 requests/s per client, so raise it first
(`PUT /admin/ratelimit` with a big capacity and refill, see frontend.md) or you will mostly measure 429s.
To measure the rate limiter itself, leave the default and read the "Rate limited (429)" row.

### Tests

| Test | What it proves |
| --- | --- |
| `LoadTestConfigTest` | arguments, optional key, duration units (30 / 30s / 2m), all kinds of bad input rejected |
| `PercentilesAndReportTest` | nearest-rank p50/p95/p99 on 1..100 ms, empty/single arrays, 429 is not an error, report contains every required row |
| `LoadTestRunnerTest` (real server, 1 s runs) | 200 → success + latencies recorded and sorted; 429 → counted as rate limited, no latencies; 503 → errors; closed port → network errors; X-API-Key header is sent |

### Known limitations

- GET only, one URL, no ramp-up/warm-up phase, no open-loop (fixed rate) mode.
- First seconds include JVM/JIT warm-up of both the tester and the gateway. For benchmark tables run a short warm-up first and then the measured run.

## Step 8 — Sliding window counter rate limiter

**Branch:** `step-8-sliding-window` (created from step 7)

### What was built

```text
ratelimit/SlidingWindowRateLimiter  lock-free "N requests per window" limiter, 2 counters per key
ratelimit/RateLimitAlgorithm        + SLIDING_WINDOW
ratelimit/RateLimitSettings         now carries both algorithms' numbers: capacity, refillPerSecond, windowLimit, window
ratelimit/RateLimitManager          builds either limiter from the settings
config                              gateway.rate-limit.algorithm + gateway.rate-limit.sliding-window.{limit, window}
admin                               PUT /admin/ratelimit accepts algorithm, windowLimit, windowSeconds; GET /admin/config shows them
```

### How the sliding window counter works (say this in an interview)

Time is cut into fixed windows (say 10 s). For each key remember the request count of the **current** window and of the **previous** window. The number of requests in the last 10 seconds is estimated as

```text
estimate = previousCount * (1 - how far we are into the current window) + currentCount
```

A request is allowed if `estimate + 1 <= limit`. Example, limit 10 per 10 s: a client sends 10 requests at 19.9 s. At 20.1 s (new window, 1% elapsed) the estimate is `10 * 0.99 + 0 = 9.9`, so the next request is refused; at 25 s the previous window weighs 50% and 5 more requests fit. A plain fixed-window counter would have allowed 10 more immediately at 20.0 s (20 requests in 0.2 s: the "boundary burst").

### Comparison table (also in Questions.md)

| | Token bucket | Sliding window counter | Fixed window | Sliding window log |
| --- | --- | --- | --- | --- |
| Memory per key | 2 numbers | 3 numbers | 2 numbers | one timestamp per request |
| Bursts | allowed up to capacity | not beyond limit per window (approx.) | up to 2x limit at boundary | exact, none |
| Accuracy | exact for its model | approximation (assumes previous window evenly spread) | exact but boundary flaw | exact |

### Design choices and reasoning

**Same lock-free technique as the token bucket**
Per-key state is an immutable `WindowState(windowIndex, previousCount, currentCount)` in an `AtomicReference`; compute the next state and `compareAndSet`, retry on conflict. A new object per update means no ABA problem and the three numbers always change together.

**State rolls forward lazily**
No timer. On each call the stored state is "rolled" to the current window index: same window → unchanged; next window → `previous = current, current = 0`; idle for 2+ windows → both zero. Rolling is done on a local copy and only saved with the successful CAS. Rejections write nothing (cheap under attack).

**`Math.floorDiv` for the window index**
`System.nanoTime()` can be negative; plain `/` rounds towards zero and would create a double-wide window around 0. Windows are aligned to the nanoTime origin, not to the wall-clock minute: fine, only the length matters.

**Accurate `Retry-After`, not just "wait for the next window"**
Telling every rejected client "wait until the window ends" would be wrong (the previous window may still weigh too much) and a lie in the other direction when it fades sooner. The limiter solves the inequality in two cases: (A) the previous window fades enough *inside* this window (`f >= 1 - room/previous`), or (B) we must wait for the next window and then for the current count (which becomes "previous") to fade. The result is rounded up to whole seconds, min 1. A property-style test proves that waiting the advertised time always leads to an allowed request in several situations.

**Floating point tolerance (`EPSILON`)**
The estimate is a `double`; the comparison allows 1e-9 slack so that "exactly at the limit" is not rejected because of rounding.

**Idle cleanup**
Same principle as the token bucket: when `now - windowIndex >= 2` both counters are effectively zero (identical to a new key), so the entry can be deleted atomically with `computeIfPresent`. The existing `RateLimitCleanupTask` calls it. A busy key is kept.

**Settings record carries both algorithms**
`RateLimitSettings(algorithm, capacity, refillPerSecond, windowLimit, window)`; the algorithm picks which numbers are used. This way `PUT /admin/ratelimit` can switch algorithm without losing the other's configuration, and every field is optional in the request (missing = keep current). Invalid values (for example a 0.1 ms window) throw in the constructor before anything is published, so the old limiter stays active.

### Tests

| Test | What it proves |
| --- | --- |
| `SlidingWindowRateLimiterTest` (13, fake clock) | limit then reject; limit/remaining numbers; key independence; **boundary burst is prevented**; previous window fades gradually (exactly 5 more allowed at 50%); full recovery after 2 idle windows; exact `Retry-After` values (9 s and 1 s cases); **waiting the advertised Retry-After is always enough**; cleanup removes only idle keys; busy key kept; invalid configuration; **100 threads x 1000 attempts: exactly `limit` allowed** |
| `SlidingWindowIntegrationTest` | real HTTP: 4th request in the window → 429 with Retry-After and never reaches the backend; other keys unaffected |
| `AdminApiIntegrationTest` (+1) | switch to `SLIDING_WINDOW` at runtime through the admin API; invalid window / unknown algorithm → 400 |

### Known limitations

- The estimate assumes the previous window's requests were evenly distributed (approximation; the exact alternative stores every timestamp).
- Per instance, like the token bucket. A distributed version would keep the two counters in Redis and update them atomically with a Lua script.

## Step 9 — README, deployment notes, admin IP allow list

**Branch:** `step-9-readme-deploy` (created from step 8)

### What was built

```text
README.md                         features, Mermaid architecture, request walk-through, how to run, test map,
                                  benchmark table with EMPTY result cells, design summary, limitations, resume bullet
docs/deployment.md                EC2 t3.micro guide: security group, Java 21, service user, scp, env file, systemd,
                                  memory notes, verification checklist, operations
deploy/systemd/gateway.service    gateway unit (-Xms128m -Xmx128m, SerialGC, hardening)
deploy/systemd/demo-backend@.service   template unit: demo-backend@8081, @8082, @8083
deploy/gateway.env.example        secrets/overrides for /etc/mini-gateway/gateway.env
docs/design.md                    final request-flow diagram with all protections
admin/AdminKeyFilter              + optional IP allow list (gateway.admin.allowed-ips)
```

### Design choices and reasoning

**Admin IP allow list (small addition needed by the deployment story)**
The original brief says "API key or IP restriction", and on EC2 the admin API shares port 8080 with the public proxy so the security group cannot hide it. `gateway.admin.allowed-ips` is an optional exact-match list compared with `request.getRemoteAddr()` (the TCP peer, which cannot be forged like `X-Forwarded-For`). Empty list = no IP restriction (key still required). Order of checks: disabled → 403, wrong network address → 403, wrong key → 401. Behind a load balancer the peer is the balancer's address, so there the restriction belongs to the balancer/security group instead (documented in the deployment guide).

**systemd units**
- Dedicated login-less user (`minigw`), `NoNewPrivileges`, `PrivateTmp`, `ProtectSystem=full`, `ProtectHome`: if the process is compromised it can do little else.
- `SuccessExitStatus=143`: the JVM exits with 128+SIGTERM(15) when stopped by systemd; this is a normal stop.
- `Restart=on-failure`: crash recovery. `LimitNOFILE=65535`: many connections need many file descriptors.
- Secrets come from `EnvironmentFile=/etc/mini-gateway/gateway.env` (root:minigw, mode 640), never from the jar or git. Spring Boot maps `GATEWAY_ADMIN_APIKEY` to `gateway.admin.api-key`.
- No `After=` on the backends: the active health check already makes start order irrelevant.
- One template unit `demo-backend@.service`: `%i` (the text after `@`) is passed to the jar as the port argument, which is exactly how the demo backend reads its port.

**JVM flags: `-Xms128m -Xmx128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m -Xss512k`**
Fixed heap, smallest GC, capped non-heap. The guide is explicit that the heap is only part of the process memory and tells the reader to *measure* (`ps -o rss`, `free -m`) instead of trusting a guess, and suggests swap as insurance.

**README benchmark table has empty result cells by design**
The brief says not to invent performance numbers. Each row says *how* to measure it (including that the consistent-hash movement percentage is printed by `ConsistentHashLoadBalancerTest`). The rows match the "numbers for the resume" list in context.md.

**Honest deployment status**
`docs/deployment.md` states that the steps were written to match the project but not yet executed on a real instance, and ends with a verification checklist. Update it after the first real deployment.

### Tests added

`AdminIpRestrictionIntegrationTest` (right key, wrong address → 403) and `AdminIpAllowedIntegrationTest` (allowed loopback address still needs the key: 401 for a wrong one).

### Final status

| Step | Branch | Content |
| --- | --- | --- |
| 1 | `step-1-skeleton-proxy-roundrobin` | multi-module skeleton, demo backend, proxy core, round robin |
| 2 | `step-2-ratelimit-tokenbucket` | token bucket, rate limit filter, cleanup, tests |
| 3 | `step-3-lb-algorithms` | weighted RR, least connections, consistent hash |
| 4 | `step-4-health-checks` | registry, active + passive health checks, run scripts |
| 5 | `step-5-circuit-breaker-retry` | circuit breaker, retry/backoff/jitter, ejection cap |
| 6 | `step-6-metrics-admin` | metrics, histogram, admin API |
| 7 | `step-7-load-tester` | load tester module |
| 8 | `step-8-sliding-window` | sliding window limiter, runtime switching |
| 9 | `step-9-readme-deploy` | README, deployment, admin IP allow list |

Each branch starts from the previous one (stacked), so the PR for step N shows only the changes of step N.

<!-- APPEND-NEXT-STEP -->
