-- Atomically replace a cached feed ID list while preserving the supplied order.
-- ARGV[1] is the TTL in milliseconds; remaining arguments are IDs.
redis.call('DEL', KEYS[1])

local count = #ARGV - 1
if count > 0 then
    for i = 2, #ARGV do
        redis.call('RPUSH', KEYS[1], ARGV[i])
    end
    redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1]))
end

return count
