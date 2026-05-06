# Architecture: Distributed API Gateway Rate Limiting

This document illustrates how requests flow through the gateway and how Redis Lua scripting guarantees atomic token-bucket decisions under concurrency.

## Request Flow Diagram

```mermaid
flowchart LR
    C[Client / Consumer] -->|HTTP Request /api/test/** + optional X-API-Key| G[Spring Cloud Gateway]
    G --> F[Custom TokenBucketRateLimiter Filter]
    F --> K{X-API-Key present and known?}
    K -->|Yes| P1[Resolve Plan: PREMIUM]
    K -->|No| P2[Resolve Plan: FREE]
    P1 --> B[Build Redis Bucket Key]
    P2 --> B
    B --> R[(Redis)]
    R --> L[[Lua Script: rate_limiter.lua]]
    L --> S{Tokens Available?}
    S -->|Yes| A[Allow Request]
    S -->|No| D[Deny Request]
    A --> U[Route to Upstream: httpbin /anything/**]
    D --> T[Return 429 Too Many Requests]
    U --> H[Response Headers: X-RateLimit-Remaining, X-RateLimit-Tier]
    T --> H
    H --> C
```

## Atomicity and Concurrency Guarantees

- The filter delegates rate-limit state transitions to a single Redis Lua script execution.
- The script performs read/refill/decrement/write in one atomic operation.
- Concurrent requests cannot interleave partial updates, preventing token over-consumption.
- This model provides deterministic allow/deny behavior across distributed gateway instances.
