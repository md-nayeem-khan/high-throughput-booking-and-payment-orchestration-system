-- Takes one token from a bucket that holds `capacity` tokens and refills fully in `window_ms`.
-- Returns { allowed (0 or 1), whole tokens left, ms until the next token, ms until full }.
-- Uses the Redis clock, so all gateway instances agree on the time.
local capacity = tonumber(ARGV[1])
local window_ms = tonumber(ARGV[2])
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'updated_at')
local tokens = tonumber(bucket[1]) or capacity
local updated_at = tonumber(bucket[2]) or now
local ms_per_token = window_ms / capacity

tokens = math.min(capacity, tokens + math.max(0, now - updated_at) / ms_per_token)

local allowed = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
end

redis.call('HSET', KEYS[1], 'tokens', tokens, 'updated_at', now)
-- An idle bucket is full again after one window, which is the same as having no bucket
redis.call('PEXPIRE', KEYS[1], window_ms)

return {
  allowed,
  math.floor(tokens),
  math.ceil(math.max(0, 1 - tokens) * ms_per_token),
  math.ceil((capacity - tokens) * ms_per_token)
}
