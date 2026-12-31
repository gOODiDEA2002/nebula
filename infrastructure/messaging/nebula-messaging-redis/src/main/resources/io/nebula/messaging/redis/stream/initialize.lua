-- KEYS: 业务流、消费组启用边界。只有成功创建新组的实例才能写入初始边界。
local boundary = redis.call('GET', KEYS[2])
if boundary then
    if not string.match(boundary, '^%d+%-%d+$') then
        return redis.error_reply('invalid stream recovery boundary')
    end
    redis.call('XPENDING', KEYS[1], ARGV[1], boundary, '+', 1)
    return boundary
end
if ARGV[2] == 'verify' then return redis.error_reply('missing stream recovery boundary') end

-- 先检查已有组，避免在只授予运行权限的节点上尝试重建组。
local pending = redis.pcall('XPENDING', KEYS[1], ARGV[1], '-', '+', 1)
if not pending.err then return redis.error_reply('missing stream recovery boundary') end
if not string.find(pending.err, 'NOGROUP', 1, true) then return pending end
if redis.acl_check_cmd and not redis.acl_check_cmd('SET', KEYS[2], '0-0', 'NX') then
    return redis.error_reply('NOPERM cannot initialize stream recovery boundary')
end
redis.call('XGROUP', 'CREATE', KEYS[1], ARGV[1], '0-0', 'MKSTREAM')
redis.call('SET', KEYS[2], '0-0', 'NX')
return '0-0'
