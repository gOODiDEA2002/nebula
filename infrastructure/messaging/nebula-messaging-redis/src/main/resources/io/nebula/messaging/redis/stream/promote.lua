-- KEYS: 业务流、延迟集合。返回下一条消息距离到期的毫秒数，-1 表示没有待投递消息。
local first = redis.call('ZRANGE', KEYS[2], 0, 0, 'WITHSCORES')
if #first == 0 then return -1 end
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
if tonumber(first[2]) > now then return tonumber(first[2]) - now end
-- 恢复检查后消费组仍可能丢失，搬运与最后一次检查必须原子执行。
if KEYS[3] then
    local boundary = redis.call('GET', KEYS[3])
    if not boundary or not string.match(boundary, '^%d+%-%d+$') then
        return redis.error_reply('missing or invalid stream recovery boundary')
    end
    redis.call('XPENDING', KEYS[1], ARGV[3], boundary, '+', 1)
end
local limit, maxLen = tonumber(ARGV[1]), tonumber(ARGV[2])
local kind = redis.call('TYPE', KEYS[1]).ok
if kind ~= 'none' and kind ~= 'stream' then return redis.error_reply('invalid destination stream') end
if redis.acl_check_cmd and not redis.acl_check_cmd('ZREM', KEYS[2], first[1]) then
    return redis.error_reply('cannot remove delayed message')
end
local entries = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', now, 'LIMIT', 0, limit)
for _, member in ipairs(entries) do
    local split = string.find(member, '\n', 1, true)
    if not split or split == 1 or split == #member then return redis.error_reply('invalid delayed entry') end
    local body = string.sub(member, split + 1)
    if maxLen > 0 then
        redis.call('XADD', KEYS[1], 'MAXLEN', '=', ARGV[2], '*', 'payload', body)
    else
        redis.call('XADD', KEYS[1], '*', 'payload', body)
    end
    redis.call('ZREM', KEYS[2], member)
end
local nextEntry = redis.call('ZRANGE', KEYS[2], 0, 0, 'WITHSCORES')
if #nextEntry == 0 then return -1 end
return math.max(0, tonumber(nextEntry[2]) - now)
