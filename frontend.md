# frontend.md — client / operator contract

**There is no web UI in this project, on purpose.** A gateway is infrastructure: its "front end" is
the HTTP contract that clients and operators see. This file documents that contract (endpoints,
headers, status codes, curl examples) and is updated at every step. If a dashboard is ever added
(e.g. a page that polls `/admin/metrics`), it will be described here.

## Who talks to the gateway?

| Actor | Uses | Port |
| --- | --- | --- |
| Client / load tester | `/api/**` (proxied) | 8080 |
| Operator (you) | `/admin/**` (step 6, needs `X-Admin-Key`) | 8080 |
| Gateway → backends | demo backends | 8081, 8082, 8083 |

## Step 1 contract: `/api/**`

Any method, any path under `/api/` is forwarded to one backend chosen by the active load-balancing algorithm.
Since step 2 every `/api/**` request first passes the rate limiter (see "Step 2 contract" below).

**Request:** method, path, query string, body and end-to-end headers are preserved. Hop-by-hop headers are removed.
**Added by the gateway (sent to backend):** `X-Forwarded-For` (client IP appended to any existing chain), `X-Request-Id`.
**Added to the response:** `X-Request-Id` (same value; client-supplied one is kept if it matches `[A-Za-z0-9._-]{1,64}`), `X-Backend-Id` (which backend answered, e.g. `backend-2`).

### Gateway-generated errors (JSON)

```json
{ "status": 503, "error": "No healthy backend available", "requestId": "c0a8..." }
```

| Status | Meaning |
| --- | --- |
| 400 | request could not be forwarded (illegal header value / method) |
| 413 | request body larger than 1 MB (configurable) |
| 502 | backend refused / dropped the connection |
| 503 | no eligible backend |
| 504 | connect or request timeout |

Any other status (200, 404, 500...) comes from the backend and is passed through unchanged.

### Try it

```powershell
curl.exe -i http://localhost:8080/api/hello                       # see X-Backend-Id rotate
curl.exe -X POST -d "hello" -H "Content-Type: text/plain" http://localhost:8080/api/echo
curl.exe "http://localhost:8080/api/slow?ms=300"
curl.exe "http://localhost:8080/api/fail?rate=1"                  # backend 500 passes through
curl.exe -H "X-Request-Id: my-trace-1" -i http://localhost:8080/api/hello
```

## Step 2 contract: rate limiting (applies to `/api/**` only)

The caller is identified by the `X-API-Key` header if present, otherwise by its IP address. Each caller has a token bucket:
a burst of `capacity` requests is allowed, then `refill-per-second` requests per second.

Every response (allowed or not) carries:

| Header | Meaning |
| --- | --- |
| `X-RateLimit-Limit` | bucket capacity |
| `X-RateLimit-Remaining` | whole tokens left |

When the bucket is empty the gateway answers **429 Too Many Requests** *without contacting any backend*:

```http
HTTP/1.1 429
Retry-After: 1
X-RateLimit-Limit: 100
X-RateLimit-Remaining: 0
Content-Type: application/json

{"status":429,"error":"Rate limit exceeded","retryAfterSeconds":1}
```

```powershell
# hammer the gateway, expect 200s then 429s (default capacity 100)
1..150 | % { curl.exe -s -o NUL -w "%{http_code} " http://localhost:8080/api/hello }
# a different API key has its own bucket
curl.exe -H "X-API-Key: alice" -i http://localhost:8080/api/hello
```

Clients should honour `Retry-After` and back off.

## Step 3 contract: choosing the load-balancing algorithm

Set at startup with `gateway.load-balancing.algorithm` (runtime switch via admin API arrives in step 6):

| Value | Behaviour the client sees |
| --- | --- |
| `ROUND_ROBIN` | backends take turns |
| `WEIGHTED_ROUND_ROBIN` | backends take turns in proportion to `weight` (e.g. 5:1:1) |
| `LEAST_CONNECTIONS` | new requests go to the backend with the fewest requests in progress |
| `CONSISTENT_HASH` | the same `X-API-Key` (or same client IP when there is no key) always reaches the same backend; adding/removing a backend moves only a small share of callers |

Try (look at the `X-Backend-Id` response header):

```powershell
$env:GATEWAY_LOADBALANCING_ALGORITHM="CONSISTENT_HASH"; java -jar gateway\target\gateway-0.0.1-SNAPSHOT.jar
1..5 | % { curl.exe -s -H "X-API-Key: alice" -D - -o NUL http://localhost:8080/api/hello | Select-String "X-Backend-Id" }
```

## Step 4 contract: health checks, failover and 503

- The gateway pings every backend's `GET /health` every 5 s. 3 failed pings in a row → the backend is taken out of rotation; 2 good pings in a row → it is let back in.
- If a backend returns 5xx / refuses connections / times out 3 times in a row for real requests it is ejected for 30 s (passive check).
- Clients therefore see, when a backend dies: a few `502`/`504`/`5xx` for the requests that hit it first, then normal answers served by the others.
- When **no** backend is available: `503 {"status":503,"error":"No healthy backend available",...}`.

```powershell
.\mvnw.cmd clean package -DskipTests
$env:GATEWAY_HEALTH_ACTIVE_INTERVAL="1s"      # faster detection for demos
.\scripts\run-local.ps1                       # 3 demo backends + gateway
1..9 | % { curl.exe -s -o NUL -w "%{http_code} " http://localhost:8080/api/hello }   # all 200
.\scripts\stop-local.ps1 -Port 8082           # kill one backend
1..9 | % { curl.exe -s -o NUL -w "%{http_code} " http://localhost:8080/api/hello }   # a few 502, then all 200
.\scripts\stop-local.ps1                      # stop everything
```

Gateway logs (`logs\gateway.log`) show state changes: `Ejecting backend-2 ...`, `backend-2 ... is UNHEALTHY ...`, `... is HEALTHY again`.

## Step 5 contract: retries and circuit breaker

**Retries (only `GET`, `HEAD`, `PUT`, `DELETE`):** if the chosen backend fails (connection error, timeout or HTTP 5xx) the gateway waits a short random time (exponential backoff with jitter) and tries again on a **different** backend, up to 3 tries in total. Clients usually never see the failure. `POST` and `PATCH` are never retried.

New response header on proxied answers: `X-Gateway-Attempts: 2` (how many tries were needed). If all tries fail the last answer is returned (a backend's 5xx unchanged, or 502/504 from the gateway).

**Circuit breaker (per backend):** when ≥ 50 % of a backend's last 10 calls failed (at least 5 calls seen) its circuit opens for 10 s: the gateway stops sending it traffic. If every backend is open, clients get `503` immediately instead of waiting for timeouts. After 10 s three probe requests are allowed; if they succeed the circuit closes.

```powershell
# flaky backend: /api/fail?rate=0.5 fails half of the calls. GET is retried, so clients mostly see 200:
1..20 | % { curl.exe -s -o NUL -w "%{http_code} " "http://localhost:8080/api/fail?rate=0.5" }
# always failing: every try fails on every backend, so you see 500s first, then circuits open and answers become fast 503s
# (gateway log: "Circuit backend-1 OPEN (failure rate 100% ...)"; after 10 s the probes start)
1..12 | % { curl.exe -s -o NUL -w "%{http_code} " "http://localhost:8080/api/fail?rate=1" }
curl.exe -i "http://localhost:8080/api/hello"      # look at X-Gateway-Attempts
```

## Step 6 contract: admin API (`/admin/**`)

Every call needs the header `X-Admin-Key: <gateway.admin.api-key>` (dev default `dev-admin-key`; **change it**; env var `GATEWAY_ADMIN_APIKEY`).
Missing/wrong key → `401`. Empty configured key → admin API disabled → `403`. Responses are JSON. Bad input → `400 {"status":400,"error":"..."}`.

| Method + path | Body | Result |
| --- | --- | --- |
| `GET /admin/metrics` | – | gateway totals + per-backend stats (below) |
| `GET /admin/backends` | – | list: id, url, weight, health, ejected, circuit, available, activeConnections, totalRequests, totalFailures, consecutiveFailures |
| `POST /admin/backends` | `{"url":"http://host:8084","weight":2}` (`weight` optional, default 1) | `201` + the new backend; `400` for bad url/weight |
| `DELETE /admin/backends/{id}` | – | `204`, or `404` if unknown |
| `GET /admin/config` | – | active load balancer + rate limit settings |
| `PUT /admin/lb` | `{"algorithm":"CONSISTENT_HASH"}` | switches algorithm immediately. Values: `ROUND_ROBIN`, `WEIGHTED_ROUND_ROBIN`, `LEAST_CONNECTIONS`, `CONSISTENT_HASH` |
| `PUT /admin/ratelimit` | `{"capacity":50,"refillPerSecond":20}` (all fields optional) | applies immediately; counters reset; invalid values → 400, old limits stay |

`GET /admin/metrics` shape:

```json
{
  "gateway": {
    "uptimeSeconds": 9, "totalRequests": 30, "requestsPerSecond": 3.0,
    "statusCodes": {"200": 28, "429": 2}, "rateLimited": 2,
    "latencyMs": {"count": 30, "p50": 25, "p95": 50, "p99": 200}
  },
  "backends": [ {"id":"backend-1","url":"http://localhost:8081","weight":1,"health":"HEALTHY","ejected":false,
                 "circuit":"CLOSED","available":true,"activeConnections":0,"totalRequests":10,"totalFailures":0,"consecutiveFailures":0} ]
}
```

- `requestsPerSecond`: average over the last 10 s. `statusCodes`/`totalRequests`/latency cover `/api/**` traffic only (including 429s and gateway errors).
- `p50/p95/p99` are **upper bounds of histogram buckets** in ms ("at most this many ms"), not exact values.
- `circuit`: `CLOSED`, `OPEN` or `HALF_OPEN`. `available` = what the load balancer sees (healthy, not ejected, circuit allows traffic).

PowerShell examples (single quotes around JSON, escaped double quotes for `curl.exe`):

```powershell
$h = @("-H","X-Admin-Key: dev-admin-key","-H","Content-Type: application/json")
curl.exe -s @h http://localhost:8080/admin/metrics
curl.exe -s @h http://localhost:8080/admin/backends
curl.exe -s @h -X POST -d '{\"url\":\"http://localhost:8084\",\"weight\":2}' http://localhost:8080/admin/backends
curl.exe -s @h -X DELETE http://localhost:8080/admin/backends/backend-4
curl.exe -s @h -X PUT -d '{\"algorithm\":\"LEAST_CONNECTIONS\"}' http://localhost:8080/admin/lb
curl.exe -s @h -X PUT -d '{\"capacity\":5,\"refillPerSecond\":1}' http://localhost:8080/admin/ratelimit
```

The admin API is not rate limited. Do not expose it publicly: restrict the port/path with a security group and use TLS in front (see deployment notes in step 9).

## Step 7 contract: the load tester (command line tool)

```text
java -jar load-tester\target\load-tester-0.0.1-SNAPSHOT.jar <url> <concurrency> <duration> [api-key]
```

| Argument | Meaning |
| --- | --- |
| `url` | full URL called with GET, e.g. `http://localhost:8080/api/hello` |
| `concurrency` | parallel clients (virtual threads), e.g. `50` |
| `duration` | `30` (seconds), `30s` or `2m` |
| `api-key` | optional; sent as `X-API-Key` (so the rate limiter uses it as the caller identity) |

Prints a table (the numbers below are placeholders for the layout, not results):

```text
----------------------------------------------
Target                       http://localhost:8080/api/hello
Concurrency                  50
Duration (measured)          30.01 s
----------------------------------------------
Total requests               ...
Requests/sec                 ...
Successful (2xx)             ...
Rate limited (429)           ...
Other 4xx                    ...
Errors (5xx + no response)   ...
----------------------------------------------
Latency p50 (2xx only)       ... ms
Latency p95 (2xx only)       ... ms
Latency p99 (2xx only)       ... ms
Latency max (2xx only)       ... ms
----------------------------------------------
```

Bad arguments print the usage text and exit with code 2.
Remember: the default per-client rate limit is 100 burst / 50 per second. For a throughput test raise it first:

```powershell
curl.exe -s -X PUT -H "X-Admin-Key: dev-admin-key" -H "Content-Type: application/json" `
  -d '{\"capacity\":1000000,\"refillPerSecond\":1000000}' http://localhost:8080/admin/ratelimit
```

## Step 8 contract: choosing the rate-limit algorithm

`gateway.rate-limit.algorithm` (or at runtime `PUT /admin/ratelimit`):

| Algorithm | Meaning for a client |
| --- | --- |
| `TOKEN_BUCKET` | bursts up to `capacity` requests are fine, then `refill-per-second` requests/s on average |
| `SLIDING_WINDOW` | at most `limit` requests in any window of length `window` (counted with a weighted previous+current window), no bursts above the limit |

Rejections are identical for both: `429`, `Retry-After`, `X-RateLimit-Limit` (capacity or window limit), `X-RateLimit-Remaining: 0`.
For the sliding window `Retry-After` is the computed time until a request would be allowed again.

Runtime change examples (all fields optional, missing = unchanged):

```powershell
curl.exe -s -X PUT -H "X-Admin-Key: dev-admin-key" -H "Content-Type: application/json" `
  -d '{\"algorithm\":\"SLIDING_WINDOW\",\"windowLimit\":20,\"windowSeconds\":10}' http://localhost:8080/admin/ratelimit
curl.exe -s -X PUT -H "X-Admin-Key: dev-admin-key" -H "Content-Type: application/json" `
  -d '{\"algorithm\":\"TOKEN_BUCKET\",\"capacity\":100,\"refillPerSecond\":50}' http://localhost:8080/admin/ratelimit
1..25 | % { curl.exe -s -o NUL -w "%{http_code} " http://localhost:8080/api/hello }    # with window limit 20: 200 x20 then 429
```

`PUT /admin/ratelimit` body fields: `algorithm`, `capacity`, `refillPerSecond`, `windowLimit`, `windowSeconds` (may be fractional, minimum 0.001).
`GET /admin/config` now returns `{"loadBalancer":"...","rateLimit":{"algorithm":"...","capacity":..,"refillPerSecond":..,"windowLimit":..,"windowSeconds":..}}`.
Switching or changing limits resets all counters.

## Step 9 contract: deployed system

- Public: only `http://<host>:8080/api/**`. Backends 8081-8083 are private. Admin: `/admin/**` with `X-Admin-Key`, and (if configured) only from `gateway.admin.allowed-ips`.
- Admin answers: `401` wrong/missing key, `403` admin disabled or caller address not allowed.
- Server-side deployment (systemd, memory flags, checklist): [docs/deployment.md](docs/deployment.md).
- The README has the benchmark table to fill in and the "how to measure" column.

## Demo backend contract (direct, ports 8081-8083)

| Endpoint | Behaviour |
| --- | --- |
| `GET /health` | `{"status":"UP"}` (used by active health check from step 4) |
| `GET /api/hello` | which instance answered (`backendId`, `port`) |
| `GET /api/slow?ms=500` | sleeps `ms` (capped at 60 s) |
| `GET /api/fail?rate=0.5` | HTTP 500 for ~`rate` of calls |
| `POST /api/echo` | returns the posted body |

Start an instance: `java -jar demo-backend\target\demo-backend-0.0.1-SNAPSHOT.jar 8082` (first arg = port).

## Config the operator can change (gateway `application.yml`)

| Key | Default | Meaning |
| --- | --- | --- |
| `gateway.admin.api-key` | dev-admin-key | value required in `X-Admin-Key`; empty disables the admin API |
| `gateway.admin.allowed-ips` | (empty) | optional exact client IPs allowed to call `/admin`; empty = no IP restriction |
| `gateway.proxy.connect-timeout` | 2s | TCP connect timeout to backend |
| `gateway.proxy.request-timeout` | 10s | whole request timeout |
| `gateway.proxy.max-request-body` | 1MB | larger → 413 |
| `gateway.load-balancing.algorithm` | ROUND_ROBIN | active algorithm at startup |
| `gateway.load-balancing.virtual-nodes` | 100 | consistent hash: ring points per backend |
| `gateway.rate-limit.enabled` | true | turn the limiter on/off |
| `gateway.rate-limit.algorithm` | TOKEN_BUCKET | `TOKEN_BUCKET` or `SLIDING_WINDOW` |
| `gateway.rate-limit.token-bucket.capacity` | 100 | max burst per key |
| `gateway.rate-limit.token-bucket.refill-per-second` | 50 | sustained rate per key |
| `gateway.rate-limit.sliding-window.limit` / `window` | 100 / 1s | max requests per window per key |
| `gateway.rate-limit.cleanup-interval` | 60s | how often idle keys are dropped |
| `gateway.health.active.enabled` | true | scheduled pings on/off |
| `gateway.health.active.interval` / `timeout` | 5s / 1s | ping period / per-ping timeout |
| `gateway.health.active.path` | /health | URL path pinged on each backend |
| `gateway.health.active.unhealthy-threshold` | 3 | failed pings in a row to mark UNHEALTHY |
| `gateway.health.active.healthy-threshold` | 2 | good pings in a row to mark HEALTHY |
| `gateway.health.passive.consecutive-failures` | 3 | failed real requests in a row to eject |
| `gateway.health.passive.ejection-time` | 30s | how long an ejected backend is skipped |
| `gateway.health.passive.max-ejection-percent` | 50 | never eject more than this share of backends at once |
| `gateway.resilience.circuit-breaker.window-size` | 10 | calls remembered per backend |
| `gateway.resilience.circuit-breaker.minimum-calls` | 5 | calls needed before judging |
| `gateway.resilience.circuit-breaker.failure-rate-percent` | 50 | open at this failure percentage |
| `gateway.resilience.circuit-breaker.open-duration` | 10s | how long the circuit stays OPEN |
| `gateway.resilience.circuit-breaker.half-open-probes` | 3 | probe calls in HALF_OPEN |
| `gateway.resilience.retry.max-attempts` | 3 | total tries (first + retries) |
| `gateway.resilience.retry.initial-backoff` / `multiplier` / `max-backoff` | 50ms / 2.0 / 1s | wait limit before a retry, growth, cap |
| `gateway.backends[n].url / weight` | 3 local demo backends | initial backends |
