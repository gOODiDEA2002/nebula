-- 仅供停机核对及显式接管使用。KEYS: 业务流、对应组的边界键。
-- ARGV: 组、inspect/adopt、预期最后投递 ID、预期待确认数、人工核定的启用边界。
local last, pending
for _, fields in ipairs(redis.call('XINFO', 'GROUPS', KEYS[1])) do
    local group = {}
    for i = 1, #fields, 2 do group[fields[i]] = fields[i + 1] end
    if group.name == ARGV[1] then
        last, pending = group['last-delivered-id'], group.pending
        break
    end
end
if not last then return redis.error_reply('NOGROUP cannot adopt unknown stream group') end
local existing = redis.call('GET', KEYS[2])
if ARGV[2] == 'inspect' then
    local start = ARGV[3] and '(' .. ARGV[3] or '-'
    return {last, tostring(pending), existing, redis.call('XPENDING', KEYS[1], ARGV[1], start, '+', 100)}
end
if ARGV[2] ~= 'adopt' or #ARGV ~= 5 then return redis.error_reply('explicit boundary required') end
if existing then return redis.error_reply('stream recovery boundary already exists') end
if last ~= ARGV[3] or tostring(pending) ~= ARGV[4] then return redis.error_reply('group position changed') end
-- 以十进制字符串比较完整 64 位序号，避免 Lua 浮点舍入。
local function greater(a, b)
    return #a > #b or (#a == #b and a > b)
end
local ms, seq = string.match(ARGV[5], '^(%d+)%-(%d+)$')
local highMs, highSeq = string.match(last, '^(%d+)%-(%d+)$')
if not ms or string.match(ms, '^0%d') or string.match(seq, '^0%d')
    or greater(seq, '18446744073709551615') or greater(ms, highMs)
    or (ms == highMs and greater(seq, highSeq)) then
    return redis.error_reply('invalid stream recovery boundary')
end
redis.call('SET', KEYS[2], ARGV[5], 'NX')
return ARGV[5]
