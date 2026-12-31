package io.nebula.messaging.redis.support;

/** 队列名只参与逻辑地址组合，前缀仅在访问 Redis 时添加一次。 */
public final class RedisMessageAddress {
    private RedisMessageAddress() {}

    public static String name(String topic, String queue) {
        return queue == null || queue.isBlank() ? topic : topic + ":" + queue;
    }

    public static String channel(String prefix, String name) {
        return prefix == null ? name : prefix + name;
    }

    public static String stream(String prefix, String name) {
        return channel(prefix, "stream:" + name);
    }
}
