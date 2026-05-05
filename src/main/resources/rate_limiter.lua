-- Token Bucket algorithm in Redis (atomic via Lua).
-- KEYS[1] = token bucket key
-- ARGV[1] = refill_rate_per_sec
-- ARGV[2] = capacity
-- ARGV[3] = requested_tokens
-- ARGV[4] = current_time_millis
-- ARGV[5] = ttl_seconds

local bucket_key = KEYS[1]
local refill_rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])
local now_ms = tonumber(ARGV[4])
local ttl_seconds = tonumber(ARGV[5])

local current_tokens = capacity
local last_refill_ms = now_ms

local bucket = redis.call("HMGET", bucket_key, "tokens", "lastRefillMs")
if bucket[1] and bucket[2] then
  current_tokens = tonumber(bucket[1])
  last_refill_ms = tonumber(bucket[2])
end

if current_tokens == nil then
  current_tokens = capacity
end

if last_refill_ms == nil then
  last_refill_ms = now_ms
end

local elapsed_ms = math.max(0, now_ms - last_refill_ms)
local tokens_to_add = (elapsed_ms / 1000.0) * refill_rate
local refreshed_tokens = math.min(capacity, current_tokens + tokens_to_add)

local allowed = 0
local remaining_tokens = refreshed_tokens
if refreshed_tokens >= requested then
  allowed = 1
  remaining_tokens = refreshed_tokens - requested
end

redis.call("HMSET", bucket_key,
  "tokens", remaining_tokens,
  "lastRefillMs", now_ms
)
redis.call("EXPIRE", bucket_key, ttl_seconds)

return {allowed, remaining_tokens}
