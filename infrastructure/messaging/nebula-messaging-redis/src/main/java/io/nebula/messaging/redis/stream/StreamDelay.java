package io.nebula.messaging.redis.stream;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

/** 延迟集合只由目标流的在线订阅或拉取访问。 */
final class StreamDelay {
    private static final RedisScript<Long> DELAY =
            RedisScript.of(new ClassPathResource("delay.lua", StreamDelay.class), Long.class);
    private static final RedisScript<Long> PROMOTE =
            RedisScript.of(new ClassPathResource("promote.lua", StreamDelay.class), Long.class);

    private StreamDelay() {}

    static void enqueue(StringRedisTemplate redis, StreamKeys keys, Duration delay, String id, String json) {
        long millis = delay.toMillis();
        if (delay.getNano() % 1_000_000 != 0) {
            millis = Math.incrementExact(millis);
        }
        Long added = redis.execute(DELAY, List.of(keys.delayed()), Long.toString(millis), id, json);
        if (!Long.valueOf(1).equals(added)) {
            throw new IllegalStateException("延迟消息未入队: " + id);
        }
    }

    static long promote(StringRedisTemplate redis, StreamKeys keys, int batchSize, long maxLen) {
        return promote(redis, keys, batchSize, maxLen, "");
    }

    static long promote(StringRedisTemplate redis, StreamKeys keys, int batchSize, long maxLen, String group) {
        List<String> targets = group.isEmpty() ? List.of(keys.stream(), keys.delayed())
                : List.of(keys.stream(), keys.delayed(), keys.boundary(group));
        Long next = redis.execute(PROMOTE, targets,
                Integer.toString(batchSize), Long.toString(maxLen), group);
        return next == null || next < 0 ? Long.MAX_VALUE : next;
    }
}
