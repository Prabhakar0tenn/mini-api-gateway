# Questions.md — interview question bank

Grouped by angle: from "explain the project" down to "why is this one line written this way".
Updated at every step; sections marked *(step N)* fill up when that step is built.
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

*(Weighted RR, least connections, consistent hashing questions are added in step 3.)*

### `BackendRegistry` and `Backend`
**Q: What is shared mutable state here and how is it protected?**
A: The list (immutable snapshot + volatile), `activeConnections` (AtomicInteger), counters (LongAdder), `state` (volatile).

**Q: How are IDs generated?**
A: `AtomicInteger` sequence → `backend-1`, `backend-2`. Never reused after removal.

**Q: What validation does `add` do and why?**
A: Non-blank http/https URL with a host, weight ≥ 1. Admin input is untrusted; a bad URL would otherwise surface as a confusing failure at request time.

---

## 7. Package `ratelimit` (step 2, 8)
*(filled in step 2 and 8)*

## 8. Package `health` (step 4)
*(filled in step 4)*

## 9. Package `resilience` (step 5)
*(filled in step 5)*

## 10. Packages `metrics` and `admin` (step 6)
*(filled in step 6)*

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

*(Load tester questions in step 7.)*

---

## 13. Testing

**Q: What is your test strategy?**
A: Unit tests for algorithms with no Spring (fast, deterministic), concurrency tests, and integration tests that start the real gateway on a random port with stub backends and send real HTTP.

**Q: Why not `TestRestTemplate`/MockMvc?**
A: `TestRestTemplate` is deprecated in Boot 4.2; and real HTTP through the real servlet container tests what clients actually see (filters, headers, timeouts).

**Q: How do you test timeouts without flakiness?**
A: Set `request-timeout=500ms` in the test and a stub that sleeps 3 s: a large margin, 504 is certain.

**Q: How do you test things that depend on time?**
A: Inject a time source (from step 2) so tests control time instead of sleeping.

**Q: Why random ports and `@DynamicPropertySource`?**
A: No port clashes on CI/parallel runs; stub ports are known only at runtime and fed into the config.

---

## 14. Deployment and operations (step 9)
*(filled in step 9)*

---

## 15. Scenario / debugging / "what if"

**Q: A backend is killed mid-traffic. What happens (today)?**
A: Step 1: requests routed to it get 502 until it is removed. After step 4/5: health checks and circuit breaker take it out of rotation and retries move idempotent requests to another backend.

**Q: Latency suddenly doubles. How do you investigate?**
A: Use the request id to trace; check per-backend latency/`X-Backend-Id`; check for a slow backend, GC pauses, thread/connection saturation, timeouts. (Metrics from step 6.)

**Q: 502 vs 503 vs 504?**
A: 502 bad gateway: backend gave an invalid/no response (connection refused). 503 unavailable: the gateway has no backend to try. 504 gateway timeout: backend took too long.

**Q: Memory grows over time. Why might that be?**
A: Unbounded maps (e.g. per-IP limiter state without cleanup), leaked counters, large bodies. Step 2 adds idle-key cleanup.

---

## 16. Scaling and future improvements

**Q: How would you scale to 10x traffic?**
A: Run multiple stateless gateway instances behind a cloud LB; tune timeouts and connection pools; move rate-limit state to Redis; add metrics/alerts; consider Netty-based I/O if the thread model becomes the bottleneck.

**Q: What would service discovery look like?**
A: Replace static `gateway.backends` with a registry (Consul/Eureka/Kubernetes endpoints) that feeds `BackendRegistry`. The registry class already isolates that change.

**Q: HTTPS?**
A: Terminate TLS at the gateway (Spring Boot SSL bundles) or at an upstream LB; use HTTPS to backends by setting `https://` URLs.
