-- Sliding-window rate limiter using a Redis sorted set.
-- KEYS[1]: rate limit key (e.g. "rl:orders:user:<uuid>")
-- ARGV[1]: now_ms
-- ARGV[2]: window_ms
-- ARGV[3]: limit
-- ARGV[4]: unique_member
-- Returns: {allowed (1/0), remaining, reset_seconds}

local key = KEYS[1]
local now = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local member = ARGV[4]

redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
local count = redis.call('ZCARD', key)

if count >= limit then
    local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
    local reset_sec = math.ceil(window / 1000)
    if #oldest >= 2 then
        reset_sec = math.max(1, math.ceil((tonumber(oldest[2]) + window - now) / 1000))
    end
    return {0, 0, reset_sec}
end

redis.call('ZADD', key, now, member)
redis.call('PEXPIRE', key, window)
local remaining = math.max(0, limit - (count + 1))
return {1, remaining, math.ceil(window / 1000)}
