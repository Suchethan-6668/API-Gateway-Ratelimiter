# Distributed API Gateway with Tiered Rate Limiting

A production-oriented **API Gateway** built with **Java 21**, **Spring Boot 3**, **Spring Cloud Gateway**, and **Redis**.  
This project demonstrates how to enforce high-throughput, low-latency request protection using a **custom Redis Lua Token Bucket rate limiter** with **per-API-key tiers**.

---

## Overview

Modern backend platforms need a control plane at the edge to prevent abuse, protect downstream services, and provide fair usage across clients.  
This gateway solves that problem by:

- Routing traffic through a centralized edge layer
- Applying custom token-bucket rate limiting per consumer
- Differentiating limits by API subscription tier (`Free` vs `Premium`)
- Guaranteeing atomic rate-limit decisions in distributed environments with Redis + Lua

This is not using the default Spring Cloud `RequestRateLimiter`; the limiter is fully custom to showcase distributed systems design and implementation skills.

---

## Benchmark Results

Validated with concurrent PowerShell load tests on a local Docker setup:

| Scenario | Concurrent Requests | HTTP 200 | HTTP 429 | HTTP 502 |
| --- | ---: | ---: | ---: | ---: |
| Free Tier (`free-key-123`) | 120 | 12 | 108 | 0 |
| Free Tier (`free-key-123`) rerun | 120 | 11 | 108 | 1 |
| Premium Tier (`premium-key-999`) | 120 | 120 | 0 | 0 |
| Premium Tier overload (`premium-key-999`) | 400 | 229 | 171 | 0 |

Interpretation:
- Free tier shows strong throttling under burst load (`429` dominant).
- Premium tier sustains the same load without throttling, then rate-limits under heavier overload.
- Rare `502` responses are upstream `httpbin` transients, not limiter policy failures.

---

## Architecture

### Core Stack

- **Spring Cloud Gateway (WebFlux)**: Non-blocking request routing and filter chain execution
- **Reactive Redis (Spring Data Redis Reactive)**: Fast shared state store for distributed bucket state
- **Redis Lua Script**: Single-step atomic token bucket computation (read, refill, decrement, persist)
- **Docker Compose**: Local orchestration for gateway + Redis with health-based startup ordering

### Request Flow

1. Client sends a request to `/api/test/**`
2. Gateway rewrites and routes the request to `https://httpbin.org/anything/**`
3. Custom filter reads `X-API-Key`:
   - `premium-key-999` -> premium bucket
   - `free-key-123` or missing/unregistered key -> strict free bucket
4. Filter executes `rate_limiter.lua` in Redis
5. Script returns `{allowed, remaining_tokens}`
6. Gateway:
   - forwards request if allowed
   - returns `429 Too Many Requests` if denied

### Why Lua + Redis for Atomicity

Rate limiting correctness depends on avoiding race conditions under concurrent traffic.  
If token read/refill/decrement were done in separate commands, parallel requests could over-consume tokens.

Using a Lua script guarantees:

- **Atomic execution**: all bucket operations run as one Redis operation
- **Consistency under concurrency**: no interleaving between bucket state transitions
- **Deterministic behavior**: each request gets a precise allow/deny result

---

## Tier Model

Configured in `ApiKeyPlanRegistry`:

- **Free Tier** (`free-key-123`, and missing/unregistered keys)
  - Capacity: `10`
  - Refill: `5 tokens/sec`
- **Premium Tier** (`premium-key-999`)
  - Capacity: `100`
  - Refill: `50 tokens/sec`

Every response includes:

- `X-RateLimit-Remaining`
- `X-RateLimit-Tier`

---

## Getting Started

### Prerequisites

- [Docker Desktop](https://www.docker.com/products/docker-desktop/) installed and running

### Run the stack

From the project root:

```bash
docker compose up --build
```

This starts:

- `redis` on `localhost:6379`
- `gateway` on `localhost:8080`

The gateway service is configured to wait until Redis is healthy before startup.

---

## Quick Verification

Single request through gateway:

```bash
curl -i "http://localhost:8080/api/test/demo"
```

Request with Premium API key:

```bash
curl -i -H "X-API-Key: premium-key-999" "http://localhost:8080/api/test/demo"
```

---

## Load Testing Examples

The examples below intentionally create burst traffic to make rate-limiting behavior visible.

### 1) Free Tier burst (expect `429` responses)

**Bash / Zsh**

```bash
for i in {1..30}; do
  code=$(curl -s -o /dev/null -w "%{http_code}" \
    -H "X-API-Key: free-key-123" \
    "http://localhost:8080/api/test/free-$i")
  echo "free[$i] -> $code"
done
```

You should observe `200` initially, followed by `429 Too Many Requests` as the bucket is exhausted.

**Windows PowerShell**

```powershell
1..30 | ForEach-Object {
  $i = $_
  $response = Invoke-WebRequest `
    -Uri "http://localhost:8080/api/test/free-$i" `
    -Headers @{ "X-API-Key" = "free-key-123" } `
    -SkipHttpErrorCheck
  Write-Output ("free[{0}] -> {1}" -f $i, [int]$response.StatusCode)
}
```

### 2) Missing key (treated as Free tier, expect `429` on burst)

**Bash / Zsh**

```bash
for i in {1..30}; do
  code=$(curl -s -o /dev/null -w "%{http_code}" \
    "http://localhost:8080/api/test/anonymous-$i")
  echo "anon[$i] -> $code"
done
```

**Windows PowerShell**

```powershell
1..30 | ForEach-Object {
  $i = $_
  $response = Invoke-WebRequest `
    -Uri "http://localhost:8080/api/test/anonymous-$i" `
    -SkipHttpErrorCheck
  Write-Output ("anon[{0}] -> {1}" -f $i, [int]$response.StatusCode)
}
```

### 3) Premium Tier burst (significantly fewer/no `429` for same load)

**Bash / Zsh**

```bash
for i in {1..30}; do
  code=$(curl -s -o /dev/null -w "%{http_code}" \
    -H "X-API-Key: premium-key-999" \
    "http://localhost:8080/api/test/premium-$i")
  echo "premium[$i] -> $code"
done
```

To force Premium into `429`, increase request count substantially:

**Bash / Zsh**

```bash
for i in {1..250}; do
  code=$(curl -s -o /dev/null -w "%{http_code}" \
    -H "X-API-Key: premium-key-999" \
    "http://localhost:8080/api/test/premium-stress-$i")
  echo "premium-stress[$i] -> $code"
done
```

**Windows PowerShell**

```powershell
1..30 | ForEach-Object {
  $i = $_
  $response = Invoke-WebRequest `
    -Uri "http://localhost:8080/api/test/premium-$i" `
    -Headers @{ "X-API-Key" = "premium-key-999" } `
    -SkipHttpErrorCheck
  Write-Output ("premium[{0}] -> {1}" -f $i, [int]$response.StatusCode)
}
```

**Windows PowerShell (Premium stress)**

```powershell
1..250 | ForEach-Object {
  $i = $_
  $response = Invoke-WebRequest `
    -Uri "http://localhost:8080/api/test/premium-stress-$i" `
    -Headers @{ "X-API-Key" = "premium-key-999" } `
    -SkipHttpErrorCheck
  Write-Output ("premium-stress[{0}] -> {1}" -f $i, [int]$response.StatusCode)
}
```

### 4) Concurrent burst tests (recommended for reliable `429` validation)

Sequential loops may not always trigger throttling because tokens are refilled while requests are in flight.  
Use concurrent bursts to create short, high-pressure traffic spikes.

For best results on Windows, prefer `ForEach-Object -Parallel` (PowerShell 7+) over `Start-Job`, because it produces a tighter burst and more consistent throttling evidence.

**Windows PowerShell (Free tier concurrent burst)**

```powershell
$results = 1..120 | ForEach-Object -Parallel {
    $n = $_
    $response = Invoke-WebRequest `
      -Uri "http://localhost:8080/api/test/free-concurrent-$n" `
      -Headers @{ "X-API-Key" = "free-key-123" } `
      -SkipHttpErrorCheck
    [pscustomobject]@{
      Request = $n
      Status  = [int]$response.StatusCode
    }
} -ThrottleLimit 120

$results | Group-Object Status | Sort-Object Name | Format-Table Name, Count
```

Expected: visible `429` count for Free tier.

**Windows PowerShell (Premium tier concurrent burst)**

```powershell
$results = 1..120 | ForEach-Object -Parallel {
    $n = $_
    $response = Invoke-WebRequest `
      -Uri "http://localhost:8080/api/test/premium-concurrent-$n" `
      -Headers @{ "X-API-Key" = "premium-key-999" } `
      -SkipHttpErrorCheck
    [pscustomobject]@{
      Request = $n
      Status  = [int]$response.StatusCode
    }
} -ThrottleLimit 120

$results | Group-Object Status | Sort-Object Name | Format-Table Name, Count
```

Expected: significantly fewer `429` responses than the Free tier for the same burst size.

### 5) Force `429` on Premium tier (high-concurrency stress case)

Premium has a much larger bucket, so use a heavier burst to trigger denials.

**Windows PowerShell (Premium `429` stress test)**

```powershell
$results = 1..400 | ForEach-Object -Parallel {
    $n = $_
    $response = Invoke-WebRequest `
      -Uri "http://localhost:8080/api/test/premium-overload-$n" `
      -Headers @{ "X-API-Key" = "premium-key-999" } `
      -SkipHttpErrorCheck
    [pscustomobject]@{
      Request = $n
      Status  = [int]$response.StatusCode
    }
} -ThrottleLimit 200

$results | Group-Object Status | Sort-Object Name | Format-Table Name, Count
```

Expected: mostly `200`, but with visible `429` once the premium bucket is exhausted.

**Bash / Zsh (Free tier concurrent burst via `xargs`)**

```bash
seq 1 80 | xargs -I{} -P 40 sh -c \
'curl -s -o /dev/null -w "%{http_code}\n" -H "X-API-Key: free-key-123" "http://localhost:8080/api/test/free-concurrent-{}"' \
| sort | uniq -c
```

**Bash / Zsh (Premium tier concurrent burst via `xargs`)**

```bash
seq 1 80 | xargs -I{} -P 40 sh -c \
'curl -s -o /dev/null -w "%{http_code}\n" -H "X-API-Key: premium-key-999" "http://localhost:8080/api/test/premium-concurrent-{}"' \
| sort | uniq -c
```

### 6) Sample observed results (local run)

The following sample outcomes were observed during local validation and are a good benchmark for expected behavior:

| Scenario | Request Pattern | Result Snapshot |
| --- | --- | --- |
| Free Tier (`free-key-123`) | 120 concurrent requests | `200: 12`, `429: 108` |
| Free Tier rerun | 120 concurrent requests | `200: 11`, `429: 108`, `502: 1` |
| Premium Tier (`premium-key-999`) | 120 concurrent requests | `200: 120` |

Notes:
- Occasional `502` can occur due to upstream public mock API instability (`httpbin`), not gateway rate limiter logic.
- The key signal is consistent `429` dominance on Free concurrent bursts and much higher acceptance on Premium.

---

## Notes for Reviewers / Recruiters

- Demonstrates custom distributed rate limiting instead of out-of-the-box filters
- Uses reactive, non-blocking gateway architecture suitable for high concurrency
- Enforces atomicity via Redis Lua scripting for correctness under parallel load
- Includes containerized local setup for easy reproduction

---

## Future Enhancements

- Persist API keys and plans in Redis or a relational database
- Add Micrometer + Prometheus + Grafana dashboards (allow/deny metrics per tier)
- Add integration tests with Testcontainers for Redis + gateway behavior
- Add dynamic per-route policies and per-method token costs

---

## Resume Bullet Points

- Designed and implemented a distributed API Gateway in **Java 21 / Spring Boot 3 / Spring Cloud Gateway**, delivering non-blocking request routing with custom policy enforcement at the edge.
- Built a **custom Redis Lua Token Bucket rate limiter** (instead of framework defaults) that executes bucket refill and token consumption atomically, improving correctness under concurrent load and preventing race-condition based overconsumption.
- Implemented **tier-aware API-key throttling** (`Free` vs `Premium`) with differentiated throughput policies, enabling monetization-ready traffic governance and fair multi-tenant resource usage.
- Containerized the full stack with **Docker Compose** (gateway + Redis + health-gated startup), reducing local environment setup time to a single command and improving reproducibility for demos and onboarding.

