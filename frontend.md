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
| `gateway.proxy.connect-timeout` | 2s | TCP connect timeout to backend |
| `gateway.proxy.request-timeout` | 10s | whole request timeout |
| `gateway.proxy.max-request-body` | 1MB | larger → 413 |
| `gateway.load-balancing.algorithm` | ROUND_ROBIN | active algorithm at startup |
| `gateway.load-balancing.virtual-nodes` | 100 | consistent hash: ring points per backend |
| `gateway.rate-limit.enabled` | true | turn the limiter on/off |
| `gateway.rate-limit.token-bucket.capacity` | 100 | max burst per key |
| `gateway.rate-limit.token-bucket.refill-per-second` | 50 | sustained rate per key |
| `gateway.rate-limit.cleanup-interval` | 60s | how often idle keys are dropped |
| `gateway.backends[n].url / weight` | 3 local demo backends | initial backends |
