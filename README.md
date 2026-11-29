# Mini API Gateway

A reverse-proxy API gateway written from scratch in Java 21 / Spring Boot 4.2: load balancing, rate limiting, health checks, circuit breaker.

> Work in progress. The full README (architecture diagram, benchmarks, deployment) is written in step 9.
> For now see [backend.md](backend.md), [frontend.md](frontend.md), [docs/design.md](docs/design.md), [Questions.md](Questions.md) and [context.md](context.md).

## Quick start

```powershell
.\mvnw.cmd clean verify
java -jar demo-backend\target\demo-backend-0.0.1-SNAPSHOT.jar 8081   # also 8082, 8083
java -jar gateway\target\gateway-0.0.1-SNAPSHOT.jar
curl.exe http://localhost:8080/api/hello
```
