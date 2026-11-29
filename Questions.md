# Questions.md — interview question bank

Grouped by angle: from "explain the project" down to "why is this one line written this way".
Updated at every step. All sections are filled now; the original "(step N)" markers in headings only say when the topic was built.
Answers are short on purpose. Say them in your own words; the details are in `backend.md`.

**Contents**
1. [Pitch and behavioural](#1-pitch-and-behavioural)
2. [Architecture and system design](#2-architecture-and-system-design)
3. [Concurrency and Java fundamentals](#3-concurrency-and-java-fundamentals)
4. [Spring Boot and framework](#4-spring-boot-and-framework)
5. [Package `proxy`](#5-package-proxy)
6. [Package `lb`](#6-package-lb-load-balancing)
7. [Package `ratelimit`](#7-package-ratelimit-step-2-8)
8. [Package `health`](#8-package-health-step-4)
9. [Package `resilience`](#9-package-resilience-step-5)
10. [Packages `metrics` and `admin`](#10-packages-metrics-and-admin-step-6)
11. [Package `config`](#11-package-config)
12. [Demo backend and load tester](#12-demo-backend-and-load-tester)
13. [Testing](#13-testing)
14. [Deployment and operations](#14-deployment-and-operations-step-9)
15. [Scenario / debugging / "what if"](#15-scenario--debugging--what-if)
16. [Scaling and future improvements](#16-scaling-and-future-improvements)
17. [File-by-file quick reference](#17-file-by-file-quick-reference-explain-this-class)
18. [Rapid fire](#18-rapid-fire-one-line-answers)

---

## 1. Pitch and behavioural

**Q: Explain the project in 30 seconds.**
A: A reverse-proxy API gateway in Java 21 / Spring Boot. Clients call one endpoint; the gateway rate-limits, picks a healthy backend using a pluggable load-balancing algorithm, forwards the request, and protects itself with health checks, retries and a circuit breaker. Everything (load balancers, limiters, breaker, metrics) is written by me, in memory, no Spring Cloud Gateway or Resilience4j.

**Q: Why did you build this instead of using Spring Cloud Gateway / Nginx?**
A: To learn how they work inside. Using them would only show configuration; building them shows concurrency, algorithms and trade-offs. In production I would use an existing gateway.

**Q: What was the hardest part?**
A: Pick one you really understood: e.g. keeping hot-path state lock-free (atomic counters, immutable snapshots), or getting the circuit breaker's HALF_OPEN probe limit right under concurrency. Have a bug story ready: the demo backend ignored its CLI port because `application.properties` overrode default properties (see `backend.md` step 1).

**Q: What would you do differently / next?**
A: Streaming bodies, distributed rate limiting with Redis + Lua, service discovery instead of static backends, TLS, proper metrics export (Prometheus), config persistence.

**Q: How did you verify performance claims?**
A: I did not invent numbers. I measured with my own load tester, on my machine/EC2, and put real results in the README table. State the hardware and test method.

**Q: How did you use AI tools while building this?**
A: As a pair programmer. I reviewed and ran everything, wrote/understood the tests, and I can explain every class. (Be honest, and be able to explain any file when asked.)

---

## 2. Architecture and system design

**Q: Draw the request path.**
A: See `docs/design.md`. Client → rate-limit filter → ProxyController → ProxyService → LoadBalancer picks a backend (healthy, circuit not open) → HttpClient forwards → response back. Health checks and metrics run on the side.

**Q: What is a reverse proxy vs a forward proxy?**
A: A forward proxy sits in front of *clients* (e.g. a corporate proxy). A reverse proxy sits in front of *servers*; clients do not know which server answered.

**Q: What does an API gateway do beyond load balancing?**
A: Single entry point; cross-cutting concerns: rate limiting, auth, routing, retries, circuit breaking, metrics, request ids. Keeps those out of each microservice.

**Q: Why Spring MVC + virtual threads and not WebFlux/Netty?**
A: A gateway waits on I/O. Virtual threads make a blocking thread-per-request model cheap (thousands of waiting threads), so I keep simple imperative code with the same scalability benefit. WebFlux would force reactive code everywhere, harder to read, debug and explain. Trade-off: a Netty-based gateway still uses fewer resources per connection at extreme scale.

**Q: Why in-memory state? What breaks?**
A: Simple, fast, no dependencies. Limits: state is lost on restart, and with several gateway instances each has its own counters (rate limits become per-instance). Fix: shared store (Redis) for limits; config in a DB/config server.

**Q: Is the gateway a single point of failure? How to fix?**
A: Yes, as one instance. Run several behind a cloud load balancer (ALB/NLB) or DNS, with health checks; make them stateless where possible (state that must be shared goes to Redis).

**Q: Layer 4 vs layer 7 load balancing?**
A: L4 balances TCP connections without reading HTTP. L7 (what I built) understands HTTP, so it can route by path/header, retry idempotent requests, and rate-limit per API key.

**Q: Why do you buffer the whole body?**
A: Simplicity and retries (body can be resent). Cost is memory, so I cap the body at 1 MB (413). Streaming is the next improvement for large uploads.

**Q: How do you add authentication?**
A: Another filter before the proxy (API key or JWT validation). Admin API already uses a static key header (step 6). JWT would verify signature/expiry and set the identity used by the rate limiter.

**Q: What are the failure modes of a gateway?**
A: Backend down (502/503), slow (504, thread/connection exhaustion), flapping, retry storms, gateway overload, memory growth (unbounded keys in rate limiter). Each has a mechanism: health checks, timeouts, breaker, backoff+jitter, cleanup task.

---

## 3. Concurrency and Java fundamentals

**Q: Why `AtomicInteger` and not `synchronized`/`int`?**
A: `int++` is read-modify-write, not atomic, so updates get lost. `synchronized` is correct but makes threads queue. `AtomicInteger` uses a CPU compare-and-swap, lock-free, and is perfect for a shared counter.

**Q: `AtomicLong` vs `LongAdder`?**
A: Both are correct. `AtomicLong` has one hot variable (CAS retries under contention). `LongAdder` spreads updates over cells and sums on read, so it scales better for write-heavy counters you read rarely (metrics). It is not good when you need an exact value atomically with other state.

**Q: What does `volatile` guarantee? What not?**
A: Visibility (a write is seen by other threads) and ordering. NOT atomicity of compound actions (`x++`). I use it for single reference swaps like "active algorithm" or an immutable list snapshot.

**Q: Why an immutable list in a volatile field for the registry?**
A: Readers (every request) get a consistent snapshot with no lock. Writers (rare) copy, modify, swap. It avoids the `size()` then `get(i)` race you could have with a mutable list.

**Q: Why is `synchronized` in `BackendRegistry.add/remove` acceptable?**
A: It is not on the hot path (admin only) and prevents two concurrent writers from overwriting each other's copy. Commented in code.

**Q: What is CAS?**
A: Compare-And-Swap: "set to new only if the current value is still X". Retry on failure. It is the basis of all Atomic classes and lock-free algorithms.

**Q: What is the ABA problem?**
A: A value changes A→B→A and a CAS wrongly thinks nothing happened. Immutable state objects (new object each time) avoid it for reference CAS.

**Q: Virtual threads: what are they, what is the catch?**
A: Lightweight threads scheduled by the JVM on a few carrier (platform) threads. When they block on I/O they unmount, so thousands can wait cheaply. Catches: long CPU-bound work still needs cores; `synchronized` blocks around blocking calls can pin the carrier (improved in newer JDKs); do not pool them; ThreadLocal-heavy code uses more memory.

**Q: Platform vs virtual threads — why does it matter here?**
A: A platform thread costs ~1 MB stack and an OS thread; a few thousand blocked ones hurt. A gateway thread mostly waits for the backend, so virtual threads give much higher concurrency with the same simple code.

**Q: How do you handle `InterruptedException`?**
A: Never swallow it. Restore the flag (`Thread.currentThread().interrupt()`) and stop work, as in `ProxyService`.

**Q: Why `Math.floorMod`?**
A: `%` on a negative int gives a negative result; the round-robin counter wraps negative after `Integer.MAX_VALUE`. `floorMod` always returns `0..n-1`.

**Q: Why records?**
A: Immutable data carriers with equals/hashCode/toString for free. Immutability = thread safety without locks.

**Q: What does `finally` guarantee in `ProxyService`?**
A: The in-flight counter is decremented whatever happens (success, timeout, exception), so the counter cannot leak.

---

## 4. Spring Boot and framework

**Q: What changed in Spring Boot 4 vs 3 that you hit?**
A: Boot 4 is modular: the web starter is `spring-boot-starter-webmvc` and test support `spring-boot-starter-webmvc-test`; Jackson 3 (`tools.jackson`); `RestTemplate` is being deprecated in favour of `RestClient`; Spring Framework 7, Tomcat 11, Jakarta Servlet 6.1. Java 17+ baseline; I use 21.

**Q: What does `@SpringBootApplication` do?**
A: `@Configuration` + `@EnableAutoConfiguration` + `@ComponentScan` from the application's package down.

**Q: How do you enable virtual threads?**
A: `spring.threads.virtual.enabled=true`. Tomcat then runs each request on a virtual thread.

**Q: What is `@ConfigurationProperties` and why records?**
A: Binds `gateway.*` YAML keys to a typed object. With a record, binding uses the constructor, so the config is immutable and validated once. `@DefaultValue` gives defaults. Spring converts `2s` to `Duration` and `1MB` to `DataSize`.

**Q: Constructor vs field injection?**
A: Constructor injection makes dependencies explicit and final, allows plain `new` in unit tests, and fails fast if something is missing.

**Q: `@RestController` vs `@Controller`? `@RestControllerAdvice`?**
A: `@RestController` = `@Controller` + `@ResponseBody` (return value is written as the body). `@RestControllerAdvice` is global exception handling for controllers.

**Q: Why `@RequestMapping("/api/**")` without a method?**
A: It matches every HTTP method, so GET/POST/PUT/DELETE/PATCH are all proxied.

**Q: Servlet Filter vs HandlerInterceptor?**
A: A Filter runs in the servlet container before Spring MVC (can reject before any controller work, works for any request). An interceptor runs inside Spring MVC around controller calls. Rate limiting fits a filter.

**Q: What does `spring-boot-maven-plugin` do?**
A: Repackages the jar into an executable "fat jar" with a launcher so `java -jar` works.

**Q: Why a parent POM with modules?**
A: One version/Java setting for all modules; build everything with one command; modules stay independent (gateway does not depend on the demo backend).

**Q: How does a `@Bean` method differ from `@Component`?**
A: `@Bean` in a `@Configuration` class lets me construct objects with custom logic (e.g. HttpClient, registry seeded from config). `@Component` is for classes I own that can be created with their constructor alone.

---

## 5. Package `proxy`

### `ProxyController`
**Q: What does it do and not do?**
A: Only translates between servlet objects and my records (`ProxyRequest`/`ProxyResponse`) and enforces the body size limit. No business logic, so `ProxyService` is testable without servlets.

**Q: How is the client IP determined? Spoofing?**
A: `getRemoteAddr()`, the TCP peer. I do not trust `X-Forwarded-For` from clients for rate limiting. If another proxy/ALB sits in front, I would trust only its address and read the right-most trusted hop.

**Q: Why use the raw request URI?**
A: Not decoded, so percent-encoded characters reach the backend exactly as sent.

**Q: Why the 1 MB limit via `readNBytes(max + 1)`?**
A: Reading one extra byte tells "exactly at limit" from "over limit" without reading the whole oversized body.

**Q: Why validate `X-Request-Id`?**
A: It goes into headers/logs; only `[A-Za-z0-9._-]{1,64}` is accepted to prevent header/log injection. Otherwise a UUID is generated.

### `ProxyService`
**Q: Walk through `forward`.**
A: Build context → ask LB → build backend request → increment active → send → map result/exception → decrement in finally.

**Q: Which status for which failure?**
A: 503 no backend, 504 timeout (`HttpTimeoutException`, which includes connect timeout), 502 other IO errors, 400 unbuildable request, 413 too big.

**Q: Why can a retry not be added blindly here?**
A: Only idempotent methods may be retried, and only if the failure happened before the backend processed it; POST could be executed twice. Step 5 adds this.

**Q: Why build the request before incrementing the counter?**
A: If building fails (bad header), nothing was sent, so there is nothing to count or undo.

### `ProxyHeaders`
**Q: What are hop-by-hop headers and why strip them?**
A: Headers meaningful only for a single connection (`Connection`, `Keep-Alive`, `Transfer-Encoding`, `Upgrade`, `TE`, `Trailer`, `Proxy-*`). A proxy has its own connections, so forwarding them would be wrong or dangerous (e.g. request smuggling).

**Q: Why remove `Host`, `Content-Length`, `Expect`?**
A: JDK `HttpClient` treats them as restricted and throws if you set them. It computes them itself.

### `ProxyException` / `ProxyExceptionHandler`
**Q: Why a custom exception with a status?**
A: Service code stays HTTP-agnostic in logic but can say which HTTP status the failure maps to; one handler turns it into a JSON body. Avoids try/catch in the controller.

---

## 6. Package `lb` (load balancing)

**Q: Which pattern and why?**
A: Strategy: `LoadBalancer` interface, one class per algorithm; `ProxyService` is unaware of which is used; `LoadBalancerManager` swaps them at runtime.

**Q: Explain round robin and its weaknesses.**
A: Rotate through backends with an atomic counter. Ignores backend capacity and current load; a slow request can pile up on one server. Fine when backends are equal and requests similar.

**Q: How do you handle counter overflow?**
A: `Math.floorMod(counter.getAndIncrement(), size)`; tested by starting near `Integer.MAX_VALUE`.

**Q: What if the backend list changes while choosing?**
A: `eligible()` reads one immutable snapshot, so a single `choose` call is consistent. Between two calls the rotation may shift; harmless.

**Q: Why `RequestContext` instead of passing raw servlet request?**
A: Decouples algorithms from servlet API, immutable, easy to build in tests; carries retry exclusions and the client key.

**Q: Why does `choose` return `Optional`?**
A: "No backend" is a normal outcome, not an error in the algorithm; the caller turns it into 503.

### Weighted round robin
**Q: Explain smooth weighted round robin.**
A: Each backend has a current weight. On every pick: add each backend's configured weight to its current weight, choose the highest, subtract the total of all weights from the chosen one. Over a cycle each backend is picked exactly `weight` times, but spread out: weights 5,1,1 give A A B A C A A rather than a burst of five A's.

**Q: Why not just repeat each backend `weight` times in a list?**
A: That is simple weighted RR and sends bursts to heavy backends (5 in a row). Smooth WRR avoids that and needs no big list.

**Q: Why did you use `synchronized` here, given you avoid locks?**
A: One pick must update the current weights of all backends together; separate atomics cannot make that a single step. The block is a few microseconds with no I/O. I documented it in code. A lock-free version would CAS an immutable map but allocates per request.

**Q: What if a backend becomes unhealthy/removed?**
A: Its stored weight is dropped on the next pick so a stale value cannot skew the schedule when it returns.

**Q: Does weight consider current load?**
A: No. Weighted RR only knows capacity ratios. Use least connections (or weighted least connections) when load varies.

### Least connections
**Q: How is the counter kept correct under concurrency?**
A: `AtomicInteger` incremented before forwarding and decremented in `finally`, so every exit path (success, timeout, exception) undoes it. An integration test proves it returns to zero.

**Q: What race condition does it have and why is it OK?**
A: The LB reads several counters while others change, so the answer may be slightly stale and two requests may pick the same backend at the same instant. Self-correcting on the next pick; locking would serialize every request. If it mattered: "power of two choices" or reserving a slot with CAS inside `choose`.

**Q: Why a tie-breaker?**
A: When all counters are equal (idle system) a plain "first minimum" would always choose backend #1. A rotating `AtomicInteger` spreads ties.

**Q: When is least connections better than round robin?**
A: When requests have very different durations (some slow). RR keeps sending to a backend stuck on slow requests; least connections stops.

**Q: Downside?**
A: Counts in-flight requests, not their cost; a backend with one huge request looks "busy" less than one with two tiny ones. Also needs accurate decrement.

### Consistent hashing
**Q: Why consistent hashing instead of `hash(key) % N`?**
A: With modulo, changing N remaps almost every key (about (N-1)/N), destroying cache locality. With a ring, adding a node moves only about 1/(N+1) of keys, and only to the new node.

**Q: What are virtual nodes and why are they needed?**
A: Each backend is placed on the ring many times (e.g. 100). With one point each, arcs are very uneven (some backends get double load). Many points average out, and when a backend leaves its load is spread over all others, not onto a single neighbour.

**Q: Why a `TreeMap`?**
A: Sorted map with `ceilingEntry`/`tailMap`: finds "first point clockwise" in O(log n). `headMap` handles wrap-around.

**Q: How do you handle an unhealthy backend?**
A: The ring contains all registered backends; while walking clockwise I skip unhealthy/excluded ones. Only that backend's keys move (to the next healthy), and they come back on recovery. Rebuilding the ring on every health change would work too but would be wasteful and slightly less stable.

**Q: When is the ring rebuilt and how is that thread-safe?**
A: Only when the backend list changes. `registry.all()` returns a new immutable list object per change, so `ring.source() == registry.all()` detects it. The ring is immutable and published via a `volatile` field; concurrent rebuilds produce equal rings so no lock is needed.

**Q: Why `String.hashCode()` is not good enough?**
A: Only 32 bits, and similar strings like `url#1`, `url#2` hash to nearby values, so a backend's virtual nodes would clump. I use 64-bit FNV-1a plus a murmur3-style mixer: no dependency, good spread.

**Q: Why MD5/SHA is not used?**
A: Not needed (no security requirement), slower, allocates, and flagged by scanners. Murmur/FNV-style hashes are the usual choice for rings.

**Q: Why name ring points by URL and not by backend id?**
A: Ids are generated per registration (`backend-4`); the same server re-added would get new positions and its keys would move. URL is the stable identity.

**Q: How do you test "minimal key movement"?**
A: Assign 10,000 keys, add a backend, assign again: every moved key must have moved to the new backend, and the moved fraction must be well below what modulo hashing would give (asserted < 40% for 3→4 nodes; ideal 25%).

**Q: What are the downsides?**
A: Hot keys still hit one backend; load balance is statistical, not exact; stickiness breaks if the backend dies (acceptable: it is a routing hint, not session storage).

**Q: What key do you hash?**
A: API key if present, else client IP (same rule as rate limiting). Behind NAT many users share an IP, so IP stickiness is coarse.

**Q: Could you support weights?**
A: Yes: multiply the number of virtual nodes by the backend weight. Not done to keep it simple.

### Strategy pattern / `LoadBalancerManager`
**Q: How do you switch algorithms safely at runtime?**
A: One `volatile` reference to the active algorithm. Requests in progress finish with the old strategy; new ones use the new one. No lock. Stateful strategies (RR counter) just continue.

### `BackendRegistry` and `Backend`
**Q: What is shared mutable state here and how is it protected?**
A: The list (immutable snapshot + volatile), `activeConnections` (AtomicInteger), counters (LongAdder), `state` (volatile).

**Q: How are IDs generated?**
A: `AtomicInteger` sequence → `backend-1`, `backend-2`. Never reused after removal.

**Q: What validation does `add` do and why?**
A: Non-blank http/https URL with a host, weight ≥ 1. Admin input is untrusted; a bad URL would otherwise surface as a confusing failure at request time.

---

## 7. Package `ratelimit` (step 2, 8)

### Token bucket (concepts)
**Q: Explain token bucket.**
A: Each client has a bucket with capacity C that refills at R tokens/second; a request takes one token; empty → 429. Allows bursts up to C while the long-run rate is R.

**Q: Token bucket vs sliding window counter — when which? Burst handling?**
A: Token bucket allows bursts (good for bursty but legit clients; smooth long-run rate) and needs 2 numbers per key. Sliding window counter limits "N requests per window" more strictly, with no burst beyond the limit; it approximates a true sliding window by weighting the previous window's count (step 8). A fixed window counter allows 2x burst at window edges; the sliding window counter fixes that cheaply. Sliding window log is exact but stores every timestamp (memory heavy). Leaky bucket smooths output to a constant rate.

**Q: What is "lazy refill" and why use it?**
A: No timer thread adds tokens; on each request I compute tokens = min(capacity, old + elapsed × rate). No background work and idle keys cost nothing.

**Q: Why is it lock-free? How?**
A: State is an immutable record in an `AtomicReference`. A thread computes the new state and does `compareAndSet`; if it fails someone else changed it, so retry. No thread blocks and no token is spent twice.

**Q: Why an immutable state object instead of two atomics (tokens, lastRefill)?**
A: The two values must change together. Two separate atomics can be observed half-updated; one reference to an immutable pair is swapped atomically.

**Q: Could the CAS loop starve a thread?**
A: In theory yes (lock-free ≠ wait-free), but every failed CAS means another thread made progress; the loop body is tiny so in practice retries are rare. Under extreme contention you could shard keys or use `synchronized` per bucket.

**Q: Why don't you write state when rejecting?**
A: Nothing changes (no token spent), so skipping the CAS makes rejected requests cheaper and avoids contention under attack. Partial tokens are not lost because `lastRefillNanos` is unchanged.

**Q: Why `nanoTime` and not `currentTimeMillis`?**
A: Monotonic: not affected by clock changes (NTP, DST), so elapsed time is never negative. Millis resolution is also too coarse for rates.

**Q: How do you compute `Retry-After`?**
A: `ceil((1 - tokens) / refillPerSecond)` seconds, at least 1: the time until one full token exists.

**Q: Floating point for tokens — any problem?**
A: Tiny rounding error is possible, but `double` has plenty of precision for these ranges, and errors cannot accumulate because state is recomputed from time. Alternative: integer "micro-tokens". I chose double for readability.

**Q: How do you stop the key map growing forever?**
A: A scheduled task removes buckets that have refilled to full (identical to a new bucket, so no information is lost). `computeIfPresent` makes check+remove atomic per entry.

**Q: What race remains in the cleanup?**
A: A thread that got the bucket just before removal may spend a token on the removed object; the key then restarts with a full bucket. At most one extra token; accepted and documented.

**Q: What is the memory cost per key?**
A: A `ConcurrentHashMap` entry + `AtomicReference` + `BucketState` + the key string: well under 200 bytes. A million keys is on the order of 100+ MB, which is why cleanup and an upper bound on keys matter.

**Q: How could an attacker bypass the limiter?**
A: Rotate `X-API-Key` values (each gets a new bucket) or use many IPs. Fix: validate API keys against a store before using them as limiter keys; limit by IP too; add global limits.

**Q: Why is the IP taken from `getRemoteAddr()` and not `X-Forwarded-For`?**
A: The header is client-controlled and spoofable. Behind a trusted load balancer I would configure the trusted proxy and take the address that proxy appended.

**Q: How do multiple gateway instances share limits?**
A: They do not today (limits are per instance, so the real limit is N × configured). Use Redis with an atomic Lua script (read tokens, refill, decrement in one step) so all instances see one counter. Trade-off: network hop per request, Redis becomes a dependency; fall back to local limiting if Redis is down.

### `RateLimitFilter`
**Q: Why a Filter, not an interceptor or inside the controller?**
A: It runs before Spring MVC, so a rejected request costs almost nothing (no body read, no backend selection). Also keeps the controller free of cross-cutting code.

**Q: What does `OncePerRequestFilter` give you?**
A: Guarantees one execution per request even with forwards/error dispatches, and `shouldNotFilter` for easy URL scoping.

**Q: Why prefix the key with `key:` / `ip:`?**
A: So an API key can never collide with an IP bucket.

**Q: What status and headers do rejected requests get?**
A: 429, `Retry-After`, `X-RateLimit-Limit`, `X-RateLimit-Remaining: 0`, small JSON body.

**Q: Why do allowed responses also carry `X-RateLimit-*`?**
A: Lets well-behaved clients slow down before hitting the limit.

**Q: Why is the admin API not rate limited?**
A: The filter only applies to `/api/**`; admin is protected by a key instead, and locking out the operator during an overload would be bad.

### `RateLimitManager` / `RateLimitCleanupTask`
**Q: How do you change limits at runtime without a race?**
A: Build a new limiter, then publish it with one volatile write. In-flight requests finish on the old limiter. Cost: counters reset.

**Q: Why is the cleanup task body wrapped in try/catch?**
A: An uncaught exception in `scheduleWithFixedDelay` silently stops all future runs.

**Q: `scheduleAtFixedRate` vs `scheduleWithFixedDelay`?**
A: Fixed rate tries to keep a constant start-to-start period and can pile up runs if one is slow; fixed delay waits after each run finishes. Cleanup should not overlap itself, so fixed delay.

**Q: Why a daemon thread?**
A: A non-daemon thread would keep the JVM alive after shutdown.

### Sliding window counter
**Q: Explain the sliding window counter.**
A: Time is split into fixed windows. Per key I keep the count of the current and previous window. The requests in the last window-length are estimated as `previous × (1 − fraction of current window elapsed) + current`. Allow if estimate + 1 ≤ limit. The previous window "slides out" as the current one progresses.

**Q: What problem does it solve compared with a fixed window counter?**
A: Boundary burst: with a fixed window a client can send `limit` requests at the end of window 1 and `limit` more at the start of window 2 (2× the limit in a moment). The weighted previous window removes that spike.

**Q: Compare the four rate limiting algorithms.**
A: *Fixed window*: simplest, 1 counter, boundary burst flaw. *Sliding window log*: exact, stores every timestamp, memory O(requests). *Sliding window counter* (mine): 2 counters, approximate, smooth. *Token bucket*: allows bursts by design, 2 numbers, controls average rate. *Leaky bucket*: like a queue draining at a constant rate; smooths output, good for traffic shaping.

**Q: When would you pick sliding window over token bucket?**
A: When the rule is "N per period" and bursts above N must not happen (e.g. SMS/OTP limits, login attempts, paid API quotas). Token bucket when short bursts are fine and the average matters.

**Q: What is the approximation error?**
A: It assumes the previous window's requests were evenly spread over that window. If they all came at its very end the estimate under-counts slightly at the beginning of the new window; if at its start it over-counts. In practice (Cloudflare reported it) the error is tiny.

**Q: How is it lock-free?**
A: Same as the token bucket: an immutable `WindowState(windowIndex, previous, current)` in an `AtomicReference`, `compareAndSet` loop. Window rollover is computed on a local copy and persisted only by a successful CAS.

**Q: Why `Math.floorDiv` for the window index?**
A: `nanoTime()` may be negative; `/` truncates towards zero and would make one double-length window around zero. `floorDiv` always rounds down.

**Q: How do you compute `Retry-After` correctly?**
A: Solve for when `previous × (1−f) + current ≤ limit − 1`. If that happens inside the current window the answer is that moment; otherwise wait for the next window and then for the (now previous) current count to fade enough. Round up to whole seconds, at least 1. A test checks that waiting the advertised time always results in an allowed request.

**Q: How is memory bounded?**
A: A background task removes keys idle for two or more windows (both counters would be zero, so deletion changes nothing). `computeIfPresent` makes check+remove atomic per key.

**Q: What if windowing is based on wall clock and the clock jumps?**
A: I use the monotonic `nanoTime` through `TimeSource`; windows are aligned to that arbitrary origin, so clock changes cannot cause negative durations. Distributed instances would need a shared wall-clock-aligned window.

**Q: How would you make it distributed?**
A: Keep the two counters in Redis per key and update them in one atomic Lua script (read, roll window, check, increment). Use `EXPIRE` of 2 windows instead of a cleanup task. Decide a failure mode if Redis is down (fail open or closed).

**Q: How does switching algorithms at runtime work?**
A: `RateLimitManager.reconfigure` builds the new limiter from the settings record and publishes it with one volatile write. Counters of the old limiter are discarded.

## 8. Package `health` (step 4)

### Concepts
**Q: Active vs passive health checks?**
A: Active: the gateway pings `/health` on a schedule; finds dead backends even without traffic and detects recovery, but takes K × interval to notice. Passive: watch real requests and eject after N consecutive failures; reacts instantly but needs real requests (some users see errors) and cannot detect recovery. I use both.

**Q: What is flapping and how do you prevent it?**
A: A backend alternating up/down because of one lost ping. Hysteresis: K failures in a row to go down, M successes in a row to come up; a result in the opposite direction resets the streak.

**Q: Why should "healthy" thresholds differ from "unhealthy"?**
A: Marking down fast (3 fails) protects users; bringing back needs a bit more proof (2 successes) so a half-recovered backend does not take full load immediately. Both tunable.

**Q: What does a good `/health` endpoint check?**
A: Whatever the service needs to serve traffic (DB, cache, disk). Mine only returns UP. Shallow vs deep checks is a trade-off: deep checks can take every backend out at once if a shared dependency fails.

**Q: Why do new backends start HEALTHY?**
A: Optimistic: a good backend serves traffic at once; a bad one is removed by checks in seconds. Starting UNHEALTHY delays good backends by M × interval.

**Q: What if all backends are unhealthy?**
A: `eligible` is empty → 503. Some systems use "panic mode" (ignore health when everything looks down) because the health checks themselves might be wrong. I return 503 honestly and mention panic mode as an extension.

### `HealthChecker`
**Q: Walk through one round.**
A: Snapshot backend list → ping all in parallel on virtual threads → for each result update that backend's success/failure streak → flip state if a threshold is reached → forget streaks of removed backends.

**Q: Why parallel pings?**
A: A dead backend costs the full timeout; sequential pings would delay detection of others by N × timeout. Virtual threads make one-thread-per-ping trivial.

**Q: Why does it use a plain `HashMap` for streaks with no lock?**
A: Only one thread (the scheduler) touches it, because `scheduleWithFixedDelay` never overlaps runs. Confinement to one thread is the simplest thread-safety. It is documented in a comment.

**Q: Why `scheduleWithFixedDelay` and catch exceptions in the task?**
A: Fixed delay waits after each finish (no overlap if a round is slow). An uncaught exception cancels future runs silently, so the body is wrapped in try/catch.

**Q: How do you test it without sleeping?**
A: `HealthProbe` is an interface; tests pass a lambda returning scripted results and call `runOnce()` directly. One integration test uses real pings with a 150 ms interval.

**Q: What happens if a ping hangs?**
A: Per-request timeout in `HttpRequest.timeout(...)` makes it fail after 1 s, which counts as a failure.

### Passive ejection / `Backend`
**Q: Why store a deadline (`ejectedUntilNanos`) instead of a boolean + timer?**
A: No timer thread to manage or forget; expiry is automatic and checked in `isEjected()`. With an injected `TimeSource` it is deterministic in tests.

**Q: Why `now - until < 0` and not `now < until`?**
A: `System.nanoTime()` can wrap around and has an arbitrary origin; the subtraction form is correct for differences even across overflow (this is how the JDK documents comparing nanoTime values).

**Q: What is probation (the streak is not reset on ejection)?**
A: When the ejection ends the backend gets traffic again; if it still fails, one failure re-ejects it because its streak is already ≥ threshold. A success clears the streak. So a dead backend costs one request per ejection window.

**Q: Can passive ejection make an outage worse? How did you prevent that?**
A: Yes. While testing I saw retries multiply failures so all 3 backends got ejected and every client got 503. I added a max-ejection-percent cap (default 50%, like Envoy's outlier detection): never eject so many backends that more than that share of the fleet is out; a lone backend is never ejected. A degraded backend is better than none.

**Q: Why count 5xx as failures? Downside?**
A: It matches "request failed" and the circuit breaker. Downside: a backend with a single broken route returning 500 could be ejected entirely. A stricter policy counts only connection errors/timeouts, or tracks per route.

**Q: Thread safety of `consecutiveFailures`?**
A: `AtomicInteger`: `incrementAndGet` and `set(0)` from many request threads. The check-then-eject has a harmless race (several threads may eject at once; eject is idempotent, it just resets the deadline).

**Q: Why does active recovery clear a passive ejection?**
A: Fresh proof of health from the dedicated endpoint should win over old failure evidence; otherwise a healthy backend would sit out the rest of its penalty.

### `BackendRegistry`
**Q: Why an immutable list + `synchronized` writers instead of `CopyOnWriteArrayList` or `ConcurrentHashMap`?**
A: Needs stable order (round robin), consistent snapshot for one `choose` call, rare writes. Immutable snapshot in a volatile field gives lock-free consistent reads. `ConcurrentHashMap` has no order; `CopyOnWriteArrayList` is similar but its `size()` then `get(i)` can race with removal.

**Q: What happens to in-flight requests when a backend is removed?**
A: They finish normally (they hold the `Backend` object). New requests will not select it.

**Q: What would you change to support thousands of backends?**
A: Index by id (map), incremental ring/weights, shard health checks. For this scope a list is fine.

## 9. Package `resilience` (step 5)

### Circuit breaker concepts
**Q: What problem does a circuit breaker solve?**
A: When a backend is failing or slow, callers keep waiting for timeouts, pile up threads/connections and make the outage worse (cascading failure). The breaker detects the failure rate, stops sending traffic (fail fast), and later tests the backend carefully.

**Q: Explain the three states.**
A: CLOSED: normal, results recorded. OPEN: calls refused immediately for a cooldown. HALF_OPEN: a few probe calls allowed; all succeed → CLOSED, any fail → OPEN again.

**Q: How many requests do you allow in HALF_OPEN and why?**
A: A configurable small number (default 3). Enough evidence that the backend is really back, but few enough not to flood a backend that is still fragile. Excess callers are refused and re-routed to other backends.

**Q: Why failure rate and a minimum number of calls rather than "1 failure opens"?**
A: One failure out of one call is 100% but meaningless. Minimum calls avoids opening on noise; a rate over a window handles flaky backends that never fail N times in a row.

**Q: How is the window implemented?**
A: A fixed-size ring buffer of booleans plus a running failure counter. Writing a new result overwrites the oldest; if the old one was a failure the counter is decremented. O(1) per result, no allocation.

**Q: Why `synchronized` here when the token bucket is lock-free?**
A: Breaker transitions change several fields together (state, window, probe counters); atomics cannot make that one step. The critical section is tiny, no I/O, and there is one lock per backend. Reads on the hot path (`allowsTraffic`) are lock-free through volatile fields.

**Q: What does `allowsTraffic()` vs `tryAcquirePermission()` mean?**
A: `allowsTraffic()` is a cheap peek used by the load balancer to skip open circuits; it reserves nothing. `tryAcquirePermission()` actually takes a probe slot (HALF_OPEN) under the lock. A peek can say yes and the acquire say no if another thread took the slot; the proxy then picks a different backend.

**Q: How does OPEN become HALF_OPEN without a timer?**
A: Lazily: the first call after the open duration moves the state. Less machinery and deterministic in tests with a fake clock.

**Q: What if the permission is acquired but the request never reports back?**
A: In HALF_OPEN the probe slot would leak and the circuit could stay stuck. The proxy guarantees a result is recorded on every path (success, IO error, timeout, interruption).

**Q: What are the known imprecisions?**
A: A call that started before the circuit opened may report late. Ignored in OPEN; in HALF_OPEN it can count as a probe result. Fix: tag permissions with a generation (what Resilience4j does).

**Q: Circuit breaker vs health check vs retry?**
A: Health checks: out-of-band pings, decide if a backend is alive. Passive ejection: quick reaction to consecutive failures. Circuit breaker: statistics over real traffic with controlled recovery. Retry: handle a single transient failure for one request. They complement each other.

**Q: Per-backend or global breaker?**
A: Per backend, so one bad server does not stop traffic to healthy ones. Finer (per route/endpoint) is possible but more state.

**Q: What does the client see when everything is open?**
A: 503 immediately instead of waiting for timeouts. That is the point of failing fast.

### Retry concepts
**Q: Which requests can you retry and why?**
A: Idempotent methods: GET, HEAD, PUT, DELETE: repeating them gives the same state. POST/PATCH are not: a retry might execute twice (double order, double charge). Even for GET make sure the failure is not "slow success".

**Q: Why exponential backoff?**
A: Gives the failing backend time to recover; waiting longer each time reduces pressure. Capped so a user is not waiting forever.

**Q: What is jitter and why full jitter?**
A: Randomising the wait. Without it, all clients that failed at the same moment retry at the same moments, producing synchronized waves (thundering herd). Full jitter (random between 0 and the backoff limit) spreads them best.

**Q: Why retry on a different backend?**
A: The failure may be specific to that server; another one likely works. I exclude already-tried backends via `RequestContext`; if no other is available, I fall back to the same one.

**Q: What is a retry storm and how would you limit it?**
A: When many requests all retry during an outage, traffic multiplies (up to max-attempts ×) and can kill a recovering backend. Limits: small max-attempts, jitter, circuit breaker, and a retry budget (e.g. retries ≤ 10% of requests). Budget not implemented; I would add it next.

**Q: What if retried request had a body?**
A: Possible because I buffer the body as `byte[]`; with streaming bodies retries would be impossible.

**Q: Does a timeout count as retryable?**
A: Yes for idempotent methods, but total latency can reach attempts × timeout. Trade-off documented.

**Q: How do you test backoff deterministically?**
A: `RetryPolicy` takes an injectable random source and exposes `backoffLimit()`, a pure function. Integration tests set `initial-backoff=1ms`.

### `ProxyService` retry loop
**Q: Walk through `forward` with a failing backend.**
A: Choose a backend excluding tried/denied ones → build request → ask breaker permission (else mark denied and choose again, not counted as an attempt) → attempt; report success/failure to breaker and passive policy → if failed and method idempotent and attempts < max, sleep backoff and loop → at the end return last response/error, or 503 if nothing could be tried.

**Q: Why build the backend request before asking the breaker for permission?**
A: If building throws (illegal header, bad method) a permission would be held with no result, and that is the client's fault anyway.

**Q: What status does the client see if all attempts fail?**
A: Whatever the last attempt produced: a backend 5xx unchanged, or 502/504 for network problems. 503 only if no backend could be tried at all.

**Q: Where would metrics for retries go?**
A: Per-attempt counters on `Backend` (requests, failures) and the `X-Gateway-Attempts` header; step 6 adds aggregate metrics.

## 10. Packages `metrics` and `admin` (step 6)

### Metrics
**Q: Why a fixed-bucket histogram and not a ring buffer of latencies? (spec asked to justify)**
A: Histogram: recording is a lock-free `LongAdder.increment()`, memory is constant, reading a percentile just walks ~18 counters, never sorts and never blocks writers; it covers ALL requests since start. Ring buffer: exact but needs a lock/CAS on the write path, a copy+sort on every read, and only represents the last N requests. Downside of the histogram: precision is limited to bucket width, so p99 is an upper bound. For exact numbers I use the load tester.

**Q: How do you compute a percentile from buckets?**
A: `rank = ceil(p/100 × total)`. Add bucket counts in order until the running total reaches the rank; the answer is that bucket's upper bound.

**Q: What are the choosing criteria for bucket boundaries?**
A: Roughly logarithmic: fine resolution where most API latencies live (1-100 ms) and coarse for slow outliers (up to 10 s). More buckets = better accuracy, more memory and more work per read. The overflow bucket catches the rest.

**Q: `LongAdder` vs `AtomicLong` vs `synchronized` counter?**
A: Many request threads increment constantly, a reader asks rarely. `LongAdder` stripes updates over cells to avoid CAS contention and sums on read. `AtomicLong` is fine at low contention. `synchronized` would serialise all requests on a metric.

**Q: How do you compute requests per second for the last 10 s without a background thread?**
A: Ten slots indexed by `epochSecond % 10`; each slot stores which second it holds. The first writer in a new second wins a CAS and clears the slot. The reader sums slots whose second is within the last 10 and divides by 10. Tiny loss possible when an increment races with the reset; fine for a gauge.

**Q: Why record metrics in a servlet filter and not in `ProxyService`?**
A: The filter sees every outcome of `/api/**` including 429s from the rate limiter, gateway errors, and exceptions. It must run before the rate limiter, which the filter order guarantees.

**Q: How do you count an exception that escapes?**
A: `try/finally` with status defaulting to 500; only a normal return replaces it with `response.getStatus()`.

**Q: Why not use Micrometer/Prometheus?**
A: The project goal is from-scratch implementation. In production I would export these counters via Micrometer so Prometheus/Grafana can scrape and alert.

**Q: What does `TreeMap` do in `snapshot()`?**
A: Keeps status codes sorted so the JSON is stable and readable.

**Q: What are the limits of these metrics?**
A: Process-local, no per-route/per-client breakdown, no histogram of backend latency, values reset on restart, percentiles are bucket bounds.

### Admin API
**Q: How is the admin API secured? Weaknesses?**
A: A static key in `X-Admin-Key` compared in constant time (`MessageDigest.isEqual`) so timing does not leak the key; empty key disables the API (fail closed). Weaknesses: single shared secret, no rotation/roles/audit, sniffable over plain HTTP. Production: TLS, private network or security-group restriction, per-user auth (e.g. JWT/mTLS) and audit logs.

**Q: What is a timing attack here?**
A: `String.equals` returns at the first mismatching character, so response time reveals how many leading characters of a guess are right; an attacker could recover the key one character at a time. Constant-time comparison removes the signal.

**Q: Why is the admin filter separate from the controller?**
A: Authentication is a cross-cutting concern; the filter rejects before any controller/serialization work and the controller stays free of security code.

**Q: How does `PUT /admin/ratelimit` apply new limits safely?**
A: `RateLimitManager.reconfigure` builds the new limiter first (constructors validate), then publishes it with one volatile write. If validation fails an exception is thrown and the old limiter stays active. Requests in flight finish with the old one.

**Q: What happens to counters when limits change?**
A: They reset (new limiter instance). Simpler than migrating state; acceptable for an admin action.

**Q: How does switching the load balancer at runtime stay safe?**
A: `LoadBalancerManager.active` is volatile; each request reads it once. Requests already past `choose` finish with the old strategy.

**Q: What happens to requests in flight when a backend is deleted?**
A: They hold a reference to the `Backend` object and finish normally; the registry just stops offering it to new requests. The consistent-hash ring rebuilds because `registry.all()` returns a new list.

**Q: Why do bad inputs return 400 through an advice scoped to `AdminController`?**
A: Validation lives in domain classes (`IllegalArgumentException`); scoping prevents the handler from changing error behaviour of the proxy path. A global handler would also catch exceptions from other controllers.

**Q: Why DTO records instead of exposing `Backend` directly?**
A: `Backend` contains atomics, a circuit breaker and internal state; a DTO defines the public JSON contract and is immutable. Changing internals does not break clients.

**Q: Is it OK that admin changes are not persisted?**
A: For this scope yes (config file is the source of truth at startup). A real system persists dynamic config (DB/Consul/etcd) and propagates it to all instances.

**Q: Why is the admin API not rate limited?**
A: An operator must be able to act during overload. It is protected by the key instead.

---

## 11. Package `config`

**Q: Why is `GatewayProperties` a record with nested records?**
A: Immutable, typed, grouped config; nested records mirror the YAML structure.

**Q: What if config has an invalid value?**
A: Binding fails and the app refuses to start (fail fast), better than failing at 3 a.m. under load.

**Q: Why is the `HttpClient` a singleton bean?**
A: It owns a connection pool and selector threads; creating one per request would be slow and leak resources. It is thread-safe.

**Q: Why `followRedirects(NEVER)` and `HTTP_1_1`?**
A: A gateway must pass 3xx through; HTTP/2 upgrade is unnecessary to backends.

---

## 12. Demo backend and load tester

**Q: Why a separate demo backend module?**
A: To simulate real upstreams (latency, failures) and run 3 instances on different ports.

**Q: How does the port come from a CLI argument?**
A: First arg is parsed in `main` and set as a *default property*. Pitfall found: `server.port` in `application.properties` overrides it.

**Q: Why `ThreadLocalRandom` in `/api/fail`?**
A: No shared state between threads, so no contention.

### Load tester (step 7)
**Q: Why virtual threads in the load tester?**
A: Each simulated client mostly waits for a response. Virtual threads make thousands of blocked clients cheap and keep the code a plain loop (no callbacks, no thread pool sizing).

**Q: Closed-loop vs open-loop load generation?**
A: Closed-loop (mine): each client waits for its response before sending the next, so offered load adapts to server speed; great for max sustainable throughput. Open-loop: requests are sent at a fixed arrival rate regardless of responses; better for latency under a given load. Closed-loop suffers from *coordinated omission*: when the server stalls, the stalled clients stop generating requests, so the tail latency looks better than it would for real users. I state this limitation.

**Q: How do you avoid the load generator itself being the bottleneck?**
A: Each worker owns its stats (thread-confined plain fields, no atomics/locks), the `HttpClient` and request are shared and thread-safe, and merging/sorting happens once at the end. Also run the tester on a different machine than the gateway for real benchmarks.

**Q: How are percentiles calculated?**
A: Keep every 2xx latency, sort once, nearest-rank: value at index `ceil(p/100 × n)` (1-based). Exact, unlike the gateway's histogram buckets.

**Q: Why report latency for 2xx only?**
A: 429s and errors are often instant (or instantly failing) and would pull percentiles down; the table says it explicitly.

**Q: Is 429 an error?**
A: No. It means the rate limiter worked. Errors are 5xx and no-response. That is what lets me report "limit 50/s, sent N, correctly blocked M".

**Q: Why measure elapsed time instead of using the requested duration?**
A: Requests in flight at the deadline still complete; dividing by measured time gives an honest requests/second.

**Q: How would you do a proper benchmark with this tool?**
A: Warm up first (JIT), run on a separate machine, raise the rate limit, run each load-balancing algorithm several times, record median and spread, note hardware and JVM flags (`-Xmx128m`), and never publish a number I cannot reproduce.

**Q: What does `maven-jar-plugin` Main-Class do?**
A: Writes the manifest entry so `java -jar load-tester.jar` finds `LoadTester.main`. No Spring Boot repackaging is needed because the tool only uses JDK classes.

---

## 13. Testing

**Q: What is your test strategy?**
A: Unit tests for algorithms with no Spring (fast, deterministic), concurrency tests, and integration tests that start the real gateway on a random port with stub backends and send real HTTP.

**Q: Why not `TestRestTemplate`/MockMvc?**
A: `TestRestTemplate` is deprecated in Boot 4.2; and real HTTP through the real servlet container tests what clients actually see (filters, headers, timeouts).

**Q: How do you test timeouts without flakiness?**
A: Set `request-timeout=500ms` in the test and a stub that sleeps 3 s: a large margin, 504 is certain.

**Q: How do you test things that depend on time?**
A: A `TimeSource` interface is injected wherever time is read. Tests use `ManualTimeSource` and call `advanceSeconds(2)`: instant, deterministic, no `Thread.sleep`.

**Q: How did you test thread-safety of the token bucket?**
A: 100 threads start together (CountDownLatch) and call `tryAcquire` 1000 times each on one key. With frozen time the number allowed must equal capacity exactly (a lost update would exceed it). With real time it must be ≤ capacity + refill × elapsed. Concurrency tests can only prove presence of bugs, not their absence; the lock-free design reasoning covers the rest.

**Q: Why latch-start all threads at once?**
A: Otherwise early threads finish before late ones start and you test nothing concurrent.

**Q: Why random ports and `@DynamicPropertySource`?**
A: No port clashes on CI/parallel runs; stub ports are known only at runtime and fed into the config.

---

## 14. Deployment and operations (step 9)

**Q: How did you deploy it?**
A: EC2 t3.micro (1 GiB), Java 21 from Amazon Corretto, jars copied with `scp`, each process a **systemd** service running as a dedicated login-less user. Gateway on 8080 (public), three demo backends from one *template unit* `demo-backend@.service` (`demo-backend@8081`...), `-Xmx128m` per JVM. Security group opens only 8080 to the world and SSH from my IP.

**Q: What does systemd give you over `nohup java -jar &`?**
A: Start on boot, restart on crash (`Restart=on-failure`), logs in journald (`journalctl -u gateway`), resource limits, sandboxing (`NoNewPrivileges`, `ProtectSystem`), dependency ordering, one standard interface (`systemctl status/stop/restart`).

**Q: What is a template unit (`demo-backend@.service`)?**
A: One unit file that can be instantiated many times; the text after `@` is `%i`. I pass it to the jar as the port argument, so `enable --now demo-backend@8081 demo-backend@8082 demo-backend@8083` creates three services from one file.

**Q: What does `SuccessExitStatus=143` mean?**
A: When systemd stops a service it sends SIGTERM; the JVM then exits with 128+15 = 143. Without this setting systemd would mark every normal stop as failed.

**Q: Why `-Xms` equal to `-Xmx`? Why SerialGC?**
A: Fixed heap avoids resizing and makes memory use predictable on a small machine. SerialGC has one GC thread and the smallest footprint, fine for a 128 MB heap. For big heaps/latency goals I would use G1/ZGC.

**Q: 128 MB heap on a 1 GB instance with four JVMs: will it fit?**
A: Heap is only part: metaspace, code cache, thread stacks and native memory add on top, so RSS is larger than 128 MB. I measure with `ps -o rss` and `free -m`, cap metaspace/stack sizes, add a swap file as insurance and could run fewer backends. I do not claim a number I did not measure.

**Q: How do you keep the admin API safe in production?**
A: Static key from an environment file (mode 640, not in git), optional exact-IP allow list compared with the TCP peer address (not spoofable like a header), disabled when no key is configured, TLS in front, never exposing backend ports. Stronger: separate management port bound to a private interface, per-user auth, audit log.

**Q: Why are secrets in an `EnvironmentFile` and not in `application.yml`?**
A: The jar and repo must not contain secrets; the file is owned by root/group with 640, and Spring Boot maps environment variables to properties (`GATEWAY_ADMIN_APIKEY` → `gateway.admin.api-key`).

**Q: How do you deploy a new version without downtime?**
A: With one instance: a few seconds of restart. Zero downtime needs two gateway instances behind a load balancer and rolling restarts (drain, restart, health check, next). The gateway shuts down gracefully on SIGTERM.

**Q: How would you monitor it?**
A: `/admin/metrics` today; next export via Micrometer/Prometheus, alert on 5xx rate, p99, open circuits, ejected backends; journald logs shipped to CloudWatch.

**Q: Why run the load tester on a different machine?**
A: On the same t3.micro it competes for CPU/RAM with the gateway and measures itself. Also t3 CPU credits can throttle long tests, so I note instance type and duration with each result.

**Q: How do you make the gateway itself highly available on AWS?**
A: At least two gateway instances in different availability zones behind an ALB/NLB with health checks on the gateway; state shared only where needed (Redis for rate limits). The backends are registered through config/service discovery.

## 15. Scenario / debugging / "what if"

**Q: A backend is killed mid-traffic. What happens?**
A: Requests routed to it fail first (502). Passive policy ejects it after 3 consecutive failures; GETs are retried on another backend so clients mostly never see it; its circuit may open; the active health check marks it UNHEALTHY after 3 failed pings; when it returns, 2 good pings bring it back. I verified this manually with real processes.

**Q: Latency suddenly doubles. How do you investigate?**
A: Use the request id to trace one request; check `/admin/metrics` (p95/p99, per-backend counters, active connections, circuit/ejected states); compare backends by `X-Backend-Id`; check for a slow backend (least connections would route around it), GC pauses, thread/connection saturation, timeouts, retries multiplying load (`X-Gateway-Attempts`).

**Q: 502 vs 503 vs 504?**
A: 502 bad gateway: backend gave an invalid/no response (connection refused). 503 unavailable: the gateway has no backend to try. 504 gateway timeout: backend took too long.

**Q: Memory grows over time. Why might that be?**
A: Unbounded maps (per-key limiter state without cleanup: handled by the cleanup task), leaked counters (handled by `finally`), big buffered bodies (1 MB cap), unbounded latency storage (histogram has fixed size), per-backend streak maps (pruned). Use a heap dump / `jcmd GC.class_histogram` to confirm.

**Q: Every backend returns 500 for a while. What does the client see?**
A: Each GET is tried up to 3 times (on different backends), the last 5xx is passed through; backends are ejected (at most 50% of the fleet), circuits open after the failure rate threshold, then clients get fast 503s until probes succeed.

**Q: Two clients share one NAT IP. What is the effect?**
A: They share one rate-limit bucket and one consistent-hash target. Use API keys to identify callers, or trust a proxy-supplied header only from trusted proxies.

**Q: A client sends a 50 MB body. What happens?**
A: The controller reads at most `max-request-body + 1` bytes and returns 413 without forwarding.

**Q: What if the backend sends a redirect?**
A: The gateway passes the 3xx through untouched (`followRedirects(NEVER)`); the client decides.

**Q: What happens on gateway shutdown?**
A: Spring Boot stops accepting new connections and the beans' destroy methods stop the scheduler threads (cleanup, health checker); health/cleanup threads are daemon threads anyway.

**Q: The clock jumps (NTP) while the gateway runs?**
A: Durations use monotonic `nanoTime`, so rate limiting, ejection deadlines and circuit cooldowns are unaffected. Only `uptime`/req-per-second slots use wall clock and would be briefly off.

**Q: You added a backend at runtime; what do the strategies do?**
A: `BackendRegistry.all()` returns a new immutable list; RR/WRR/LeastConnections read the snapshot on every call, consistent hashing notices the new list reference and rebuilds its ring.

---

## 16. Scaling and future improvements

**Q: How would you scale to 10x traffic?**
A: Run multiple stateless gateway instances behind a cloud LB; tune timeouts and connection pools; move rate-limit state to Redis; add metrics/alerts; consider Netty-based I/O if the thread model becomes the bottleneck.

**Q: What would service discovery look like?**
A: Replace static `gateway.backends` with a registry (Consul/Eureka/Kubernetes endpoints) that feeds `BackendRegistry`. The registry class already isolates that change.

**Q: HTTPS?**
A: Terminate TLS at the gateway (Spring Boot SSL bundles) or at an upstream LB; use HTTPS to backends by setting `https://` URLs.

---

## 17. File-by-file quick reference ("explain this class")

For each file: what it is, the one thing to remember, and the question that is usually asked about it.

| File | What it is / the thing to remember | Typical question |
| --- | --- | --- |
| `proxy/ProxyController` | servlet ⇄ records translation, body limit, request id | "why is there no business logic here?" |
| `proxy/ProxyService` | the retry loop: choose → build → permission → attempt → report → backoff | "walk me through a failing request" |
| `proxy/ProxyHeaders` | hop-by-hop + restricted header filtering | "why strip headers?" |
| `proxy/ProxyException(+Handler)` | status-carrying exception → JSON | "why not return ResponseEntity from the service?" |
| `lb/LoadBalancer` | the strategy interface | "which pattern, why Optional?" |
| `lb/RoundRobinLoadBalancer` | `AtomicInteger` + `floorMod` | "what happens on overflow?" |
| `lb/WeightedRoundRobinLoadBalancer` | nginx smooth algorithm, one `synchronized` block | "why a lock here?" |
| `lb/LeastConnectionsLoadBalancer` | scans `activeConnections`, tie-break rotation | "what race does it have?" |
| `lb/ConsistentHashLoadBalancer` | TreeMap ring, FNV-1a+mix hash, ring rebuilt on list-reference change | "virtual nodes? minimal movement?" |
| `lb/LoadBalancerManager` | volatile active strategy | "how do you switch safely at runtime?" |
| `lb/RequestContext` | immutable request info incl. excluded backends | "why a record?" |
| `ratelimit/TokenBucketRateLimiter` | CAS on immutable `BucketState`, lazy refill, full-bucket cleanup | "why lock-free, what is ABA?" |
| `ratelimit/SlidingWindowRateLimiter` | 2 counters, weighted estimate, exact Retry-After | "boundary burst?" |
| `ratelimit/RateLimitFilter` | servlet filter, 429 + headers, key prefix | "filter vs interceptor?" |
| `ratelimit/RateLimitManager` | build-validate-then-publish a new limiter | "how are limits changed at runtime?" |
| `ratelimit/RateLimitCleanupTask` | daemon scheduler, try/catch | "why catch inside the task?" |
| `health/Backend` | atomics + volatile; availability = healthy ∧ not ejected ∧ circuit allows | "which fields are shared and how are they protected?" |
| `health/BackendRegistry` | immutable list in a volatile, synchronized writers | "why not ConcurrentHashMap/COW list?" |
| `health/HealthChecker` | parallel pings, K/M hysteresis, thread-confined streaks | "why no lock around the HashMap?" |
| `health/PassiveHealthPolicy` | N consecutive failures → eject; probation; max-ejection cap | "can it cause a total outage?" |
| `health/HttpHealthProbe` | GET /health, 2xx within timeout | "what counts as healthy?" |
| `resilience/CircuitBreaker` | state machine, ring-buffer window, per-backend lock, lock-free peek | "HALF_OPEN rules?" |
| `resilience/RetryPolicy` | idempotent only, exponential backoff + full jitter | "thundering herd?" |
| `metrics/LatencyHistogram` | fixed buckets of `LongAdder` | "histogram vs ring buffer?" |
| `metrics/RecentRate` | slot-per-second ring for req/s | "how without a background thread?" |
| `metrics/MetricsFilter` | measures status + latency of every /api request | "why a filter and why before the limiter?" |
| `admin/AdminKeyFilter` | constant-time key compare, IP allow list, fail-closed | "timing attack?" |
| `admin/AdminController` | thin mapping to managers | "where is the logic?" |
| `config/GatewayProperties` | nested immutable records bound from YAML | "why records, what is `@DefaultValue`?" |
| `config/GatewayConfig` | wires beans, converts properties to domain settings | "why not annotate the domain classes?" |
| `common/TimeSource` | injectable clock | "how do you test time?" |
| `demo-backend/DemoBackendApplication` | port from first CLI arg as a default property | "why did the port argument not work at first?" |
| `load-tester/LoadTestRunner` | N virtual threads, thread-confined stats, merge at the end | "why no atomics?" |

## 18. Rapid fire (one-line answers)

- **Why Java 21?** LTS with virtual threads, records, switch expressions, `Thread.sleep(Duration)`.
- **Virtual thread vs reactive?** Blocking style, same scalability for I/O-bound work.
- **`LongAdder` vs `AtomicLong`?** Adder for write-heavy counters read rarely.
- **CAS?** Compare-and-swap, the lock-free primitive behind atomics.
- **ABA?** A→B→A hides a change; immutable new objects avoid it.
- **Why `volatile`?** Visibility across threads for single reads/writes, not for `x++`.
- **Happens-before for `Future.get()`?** Everything the task did is visible to the caller after `get()`.
- **`ConcurrentHashMap.computeIfAbsent`?** Atomic per key, creates the value once.
- **Round robin overflow?** `Math.floorMod`.
- **Smooth WRR sequence for 5,1,1?** A A B A C A A.
- **Why virtual nodes?** Even spread and graceful removal.
- **Token bucket vs sliding window?** Burst-friendly vs strict per-window.
- **Boundary burst?** Fixed windows allow 2× the limit across the boundary.
- **429 vs 503?** Client is too fast vs service cannot serve.
- **502 / 503 / 504?** Bad answer or unreachable / no backend / timeout.
- **Circuit states?** CLOSED, OPEN, HALF_OPEN.
- **Why jitter?** Break synchronized retry waves.
- **Which methods are idempotent?** GET, HEAD, PUT, DELETE (and OPTIONS); not POST/PATCH.
- **Active vs passive checks?** Pings vs watching real traffic.
- **Flapping?** Up/down oscillation; fixed by K-in-a-row and M-in-a-row thresholds.
- **Why cap ejections?** A partial outage must not become a total one.
- **Why constant-time compare?** Prevents key recovery by timing.
- **Why fail closed for an empty admin key?** Forgetting config must not open the admin API.
- **`@ConfigurationProperties` + records?** Immutable typed config, fail fast on bad values.
- **Boot 4 starter name?** `spring-boot-starter-webmvc`.
- **Boot 4 JSON library?** Jackson 3 (`tools.jackson`).
- **Hop-by-hop headers?** Per-connection headers a proxy must not forward.
- **Why not stream bodies?** Simplicity and retries; cost is memory (1 MB cap).
- **Distributed rate limit?** Redis + atomic Lua script.
- **Single point of failure?** Run several gateways behind a load balancer.
- **How do you prove thread safety?** Reasoning (immutable state, CAS, confinement) plus 100-thread tests that assert exact totals.
