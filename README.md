# Mini API Gateway

A reverse-proxy API gateway written from scratch in Java 21 / Spring Boot 4.2: load balancing, rate limiting, health checks, circuit breaker.

> Work in progress. The full README (architecture diagram, benchmarks, deployment) is written in step 9.
> For now see [backend.md](backend.md), [frontend.md](frontend.md), [docs/design.md](docs/design.md), [Questions.md](Questions.md) and [context.md](context.md).

## Quick start

```powershell
.\mvnw.cmd clean verify
.\scripts\run-local.ps1       # 3 demo backends (8081-8083) + gateway (8080); stop with .\scripts\stop-local.ps1
curl.exe http://localhost:8080/api/hello
```
