-- KEYS: 业务流、启用边界、失败流、延迟集合。ARGV: 动作、组、持有者、超时毫秒、重试上限、记录 ID 或游标、轮次或扫描量、领取上限、扫描终点（含）。
local stream, group, owner = KEYS[1], ARGV[2], ARGV[3]
local action, timeout, retries = ARGV[1], tonumber(ARGV[4]), tonumber(ARGV[5])
local id, number = ARGV[6], tonumber(ARGV[7])

local function fail(entry, body, messageId, reason)
    -- 先确认可以结束原记录。失败流不可写时保留本条待确认状态，不丢弃同批已认领的消息。
    if redis.acl_check_cmd and not redis.acl_check_cmd('XACK', stream, group, entry[1]) then
        return redis.error_reply('cannot acknowledge original stream record')
    end
    local saved = redis.pcall('XADD', KEYS[3], '*', 'stream', stream, 'group', group, 'recordId', entry[1],
        'messageId', messageId, 'deliveries', entry[4], 'reason', reason, 'payload', body)
    if type(saved) == 'table' and saved.err then return saved end
    return redis.call('XACK', stream, group, entry[1])
end

local function handle(entry)
    local recordId = entry[1]
    -- 先检查原文。直接 XCLAIM 已裁剪的 ID 可能使 Redis 清除该待确认项。
    local rows = redis.call('XRANGE', stream, recordId, recordId)
    if #rows == 0 then return fail(entry, '', '', 'trimmed') end
    if action == 'unread' then
        -- 从未进入回调，只归还本次领取。首次领取也可归零。
        local ids = redis.call('XCLAIM', stream, group, '__nebula_retry__', 0, recordId,
            'IDLE', timeout, 'RETRYCOUNT', entry[4] - 1, 'JUSTID')
        return #ids
    end
    local fields, body = rows[1][2], nil
    for i = 1, #fields, 2 do
        if fields[i] == 'payload' then body = fields[i+1] end
    end
    if not body then return fail(entry, cjson.encode(fields), '', 'missing_payload') end
    local ok, message = pcall(cjson.decode, body)
    if not ok or type(message) ~= 'table' then return fail(entry, body, '', 'invalid_payload') end
    local messageId = type(message.id) == 'string' and message.id or ''
    local maximum = math.min(retries, tonumber(message.maxRetryCount) or retries)
    if action == 'reject' then return fail(entry, body, messageId, 'rejected') end
    if entry[4] > maximum then return fail(entry, body, messageId, 'retries_exhausted') end
    if action == 'release' then
        -- JUSTID 只转交重试资格，下一次实际认领才增加次数。
        local ids = redis.call('XCLAIM', stream, group, '__nebula_retry__', 0, recordId, 'IDLE', timeout, 'JUSTID')
        return #ids
    end
    local claimed = redis.call('XCLAIM', stream, group, owner, timeout, recordId)
    if #claimed > 0 then return {recordId, body, entry[4] + 1} end
    return 0
end

if action ~= 'recover' and action ~= 'recover-one' then
    local row = redis.call('XPENDING', stream, group, id, id, 1)[1]
    if not row or row[2] ~= owner or row[4] ~= number then return {0} end
    if action == 'ack' then return {redis.call('XACK', stream, group, id)} end
    if action ~= 'release' and action ~= 'reject' and action ~= 'unread' then return redis.error_reply('invalid disposition') end
    local result = handle(row)
    if type(result) == 'table' and result.err then return result end
    return {result}
end

local boundary = redis.call('GET', KEYS[2])
if not boundary or not string.match(boundary, '^%d+%-%d+$') then
    return redis.error_reply('missing or invalid stream recovery boundary')
end
local cursor = id == '' and boundary or id
local upper = ARGV[9] or '+'
local rows = redis.call('XPENDING', stream, group, '(' .. cursor, upper, number)
-- 空闲流无需单独发起延迟投递请求。
local page = {'', timeout, redis.call('EXISTS', KEYS[4]), '', 0}
for i, entry in ipairs(rows) do
    page[5] = i
    if entry[3] >= timeout then
        local claimed = handle(entry)
        if type(claimed) == 'table' then
            if claimed.err then
                page[4] = entry[1] .. ': ' .. claimed.err
            else
                page[#page + 1] = claimed
                if action == 'recover-one' or #page - 5 >= tonumber(ARGV[8] or number) then break end
            end
        end
    else
        page[2] = math.min(page[2], timeout - entry[3])
    end
end
if page[5] < #rows or #rows == number then
    local last = rows[page[5]][1]
    if last ~= upper then page[1] = last end
end
return page
