package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.consumer.MessageConsumer.ConsumerConfig;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 推送与拉取共用的投递凭据、认领和确认逻辑。 */
@Slf4j
final class StreamRecovery {
    private static final RedisScript<String> INITIALIZE =
            RedisScript.of(new ClassPathResource("initialize.lua", StreamRecovery.class), String.class);
    private static final RedisScript<List> PENDING =
            RedisScript.of(new ClassPathResource("pending.lua", StreamRecovery.class), List.class);

    private final StringRedisTemplate redis;
    private final String group;
    private final String owner;

    StreamRecovery(StringRedisTemplate redis, String group, String owner) {
        this.redis = redis;
        this.group = group;
        this.owner = owner;
    }

    String initialize(StreamKeys keys) {
        return checkGroup(keys, "initialize");
    }

    void verify(StreamKeys keys) {
        checkGroup(keys, "verify");
    }

    private String checkGroup(StreamKeys keys, String action) {
        String boundary = redis.execute(INITIALIZE, List.of(keys.stream(), keys.boundary(group)), group, action);
        if (boundary == null) {
            throw new IllegalStateException("未取得消费组启用边界: " + keys.stream() + "/" + group);
        }
        return boundary;
    }

    record Delivery(String recordId, String body, int attempt) {}
    record Page(String cursor, long nextCheckMillis, boolean delayed, int scanned, List<Delivery> deliveries) {}

    Page recover(StreamKeys keys, String cursor, int scanSize, int limit, ConsumerConfig config) {
        return recover(keys, cursor, scanSize, limit, config, "recover");
    }

    Page recoverOne(StreamKeys keys, String cursor, int count, ConsumerConfig config) {
        return recover(keys, cursor, count, 1, config, "recover-one");
    }

    boolean returnUnread(StreamKeys keys, Delivery delivery, ConsumerConfig config) {
        var result = execute(keys, "unread", delivery.recordId(), delivery.attempt(), config);
        return Long.valueOf(1).equals(result.getFirst());
    }

    private Page recover(StreamKeys keys, String cursor, int count, int limit, ConsumerConfig config, String action) {
        List<?> page = execute(keys, action, cursor, count, config, limit);
        List<Delivery> deliveries = new ArrayList<>();
        if (!"".equals(page.get(3))) {
            log.error("消息转入失败流失败，原记录仍待确认: stream={}, group={}, error={}",
                    keys.stream(), group, page.get(3));
        }
        for (int i = 5; i < page.size(); i++) {
            List<?> tuple = (List<?>) page.get(i);
            deliveries.add(new Delivery((String) tuple.get(0), (String) tuple.get(1),
                    Math.toIntExact((Long) tuple.get(2))));
        }
        return new Page((String) page.get(0), (Long) page.get(1), Long.valueOf(1).equals(page.get(2)),
                Math.toIntExact((Long) page.get(4)), deliveries);
    }

    <T> Message<T> decode(String stream, Delivery delivery, RedisMessageSerializer serializer, Class<T> payloadType) {
        return receipt(stream, delivery, serializer.deserialize(delivery.body(), payloadType));
    }

    <T> Message<T> receipt(String stream, Delivery delivery, Message<T> message) {
        Map<String, String> headers = message.getHeaders();
        headers.put("_recordId", delivery.recordId());
        headers.put("_streamKey", stream);
        headers.put("_consumerGroup", group);
        headers.put("_consumerName", owner);
        headers.put("_deliveryCount", Integer.toString(delivery.attempt()));
        headers.remove("_disposition");
        message.setRetryCount(delivery.attempt() - 1);
        return message;
    }

    boolean settle(Message<?> message, String action, ConsumerConfig config) {
        Map<String, String> headers = message.getHeaders();
        String id = headers.get("_recordId");
        String key = headers.get("_streamKey");
        if (id == null || key == null || !group.equals(headers.get("_consumerGroup"))
                || !owner.equals(headers.get("_consumerName"))) {
            return false;
        }
        // 显式拒绝失败或结果不明时也禁止本轮自动确认。
        headers.put("_disposition", "unconfirmed");
        int attempt = Integer.parseInt(headers.get("_deliveryCount"));
        List<?> result = execute(new StreamKeys(key), action, id, attempt, config);
        boolean accepted = Long.valueOf(1).equals(result.getFirst());
        if (accepted) {
            headers.put("_disposition", action);
        }
        return accepted;
    }

    private List<?> execute(StreamKeys keys, String action, String id, int number, ConsumerConfig config) {
        return execute(keys, action, id, number, config, 0);
    }

    private List<?> execute(StreamKeys keys, String action, String id, int number, ConsumerConfig config, int limit) {
        List<String> scriptKeys = switch (action) {
            case "ack" -> List.of(keys.stream());
            case "recover", "recover-one" -> List.of(keys.stream(), keys.boundary(group), keys.failures(group), keys.delayed());
            default -> List.of(keys.stream(), keys.boundary(group), keys.failures(group));
        };
        return redis.execute(PENDING, scriptKeys,
                action, group, owner, Long.toString(Math.max(1, config.getConsumeTimeout().toMillis())),
                Integer.toString(Math.max(0, config.getMaxRetries())), id, Integer.toString(number), Integer.toString(limit));
    }
}
