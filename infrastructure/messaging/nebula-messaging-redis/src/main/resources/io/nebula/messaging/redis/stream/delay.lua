-- Redis 服务端时间是到期判断的唯一时钟。同一正文按业务 ID 区分。
local time = redis.call('TIME')
local delay = tonumber(ARGV[1])
local due = time[1] * 1000 + math.ceil(time[2] / 1000) + delay
if delay <= 0 or due > 9007199254740991 then return redis.error_reply('invalid delay') end
return redis.call('ZADD', KEYS[1], 'NX', due, ARGV[2] .. '\n' .. ARGV[3])
