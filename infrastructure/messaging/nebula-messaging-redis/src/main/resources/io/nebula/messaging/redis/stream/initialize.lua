-- KEYS: 业务流、消费组启用边界。首次新读取之前一次性记录原组最后投递的 ID。
local boundary = redis.call('GET', KEYS[2])
if boundary and not string.match(boundary, '^%d+%-%d+$') then
    return redis.error_reply('invalid stream recovery boundary')
end
if boundary then
    -- 边界不会随消费组删除。只取一条待确认记录来检查流和组均存在。
    redis.call('XPENDING', KEYS[1], ARGV[1], '-', '+', 1)
    return boundary
end
if ARGV[2] == 'verify' then return redis.error_reply('missing stream recovery boundary') end

local result = redis.pcall('XGROUP', 'CREATE', KEYS[1], ARGV[1], '0-0', 'MKSTREAM')
local last = '0-0'
if result.err then
    if not string.find(result.err, 'BUSYGROUP', 1, true) then return result end
    last = nil
    for _, group in ipairs(redis.call('XINFO', 'GROUPS', KEYS[1])) do
        local info = {}
        for i = 1, #group, 2 do info[group[i]] = group[i + 1] end
        if info.name == ARGV[1] then last = info['last-delivered-id'] end
    end
    if not last then return redis.error_reply('missing last-delivered-id') end
end
redis.call('SET', KEYS[2], last, 'NX')
return boundary or last
