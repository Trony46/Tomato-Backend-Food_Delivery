-- Atomically evicts a rider from GEO + heartbeat ONLY IF their last ping
-- is still older than cutoff_ms. Prevents a racing location ping from being wiped.
-- KEYS[1]: riders:heartbeat (ZSET)
-- KEYS[2]: riders:geo (GEO/ZSET)
-- KEYS[3]: riders:meta prefix (e.g. "rider:meta:")
-- ARGV[1]: cutoff_ms
-- ARGV[2]: max_batch

local stale = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
local evicted = {}

for _, rider_id in ipairs(stale) do
    local score = redis.call('ZSCORE', KEYS[1], rider_id)
    if score and tonumber(score) <= tonumber(ARGV[1]) then
        redis.call('ZREM', KEYS[1], rider_id)
        redis.call('ZREM', KEYS[2], rider_id)
        redis.call('HSET', KEYS[3] .. rider_id, 'online', '0')
        table.insert(evicted, rider_id)
    end
end

return evicted
