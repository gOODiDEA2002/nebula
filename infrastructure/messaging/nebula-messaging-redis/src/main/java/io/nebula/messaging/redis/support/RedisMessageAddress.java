package io.nebula.messaging.redis.support;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Pub/Sub 沿用原频道，Stream 在领取前就要隔离可能重名的地址。 */
public final class RedisMessageAddress {
    private RedisMessageAddress() {}

    public static String name(String topic, String queue) {
        return queue == null || queue.isBlank() ? topic : topic + ":" + queue;
    }

    public static String channel(String prefix, String name) {
        return prefix == null ? name : prefix + name;
    }

    public static String stream(String prefix, String topic) {
        return stream(prefix, topic, null);
    }

    public static String stream(String prefix, String topic, String queue) {
        if (queue != null && !queue.isBlank()) {
            return channel(prefix, "stream-v2:q:" + encode(topic) + ":" + encode(queue));
        }
        return channel(prefix, topic.contains(":") ? "stream-v2:t:" + encode(topic) : "stream:" + topic);
    }

    private static String encode(String part) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(part.getBytes(StandardCharsets.UTF_8));
    }
}
