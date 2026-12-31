package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.config.RedisMessagingProperties;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import io.nebula.messaging.redis.support.RedisMessageAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.ObjectRecord;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

abstract class RedisFixture {
    final String topic = "test-" + UUID.randomUUID();
    final RedisMessagingProperties properties = new RedisMessagingProperties();
    final RedisMessageSerializer serializer = new RedisMessageSerializer();
    final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    final List<RedisStreamConsumer<?>> consumers = new ArrayList<>();
    LettuceConnectionFactory factory;
    StringRedisTemplate redis;
    StreamMessageListenerContainer<String, ObjectRecord<String, String>> listener;
    RedisStreamProducer<String> producer;

    @BeforeEach
    void openRedis() {
        properties.setChannelPrefix("custom:");
        properties.getStream().setPollTimeout(40);
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("NEBULA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        var options = StreamMessageListenerContainer.StreamMessageListenerContainerOptions.builder()
                .executor(executor)
                .batchSize(properties.getStream().getBatchSize())
                .pollTimeout(Duration.ofMillis(properties.getStream().getPollTimeout()))
                .targetType(String.class).build();
        listener = StreamMessageListenerContainer.create(factory, options);
        producer = new RedisStreamProducer<>(redis, properties, serializer);
    }

    RedisStreamConsumer<String> consumer() {
        return typedConsumer();
    }

    <T> RedisStreamConsumer<T> typedConsumer() {
        var consumer = new RedisStreamConsumer<T>(redis, properties, serializer, listener, executor);
        consumers.add(consumer);
        return consumer;
    }

    String key() {
        return properties.getChannelPrefix() + "stream:" + topic;
    }

    String queueKey(String queue) {
        return RedisMessageAddress.stream(properties.getChannelPrefix(), topic, queue);
    }

    MessageHandler<String> handler(Consumer<Message<String>> action) {
        return new MessageHandler<>() {
            public void handle(Message<String> message) { action.accept(message); }
            public Class<String> getMessageType() { return String.class; }
        };
    }

    @AfterEach
    void closeRedis() {
        consumers.forEach(RedisStreamConsumer::stop);
        listener.stop();
        executor.close();
        List<String> keys = new ArrayList<>();
        // 保留完整的三字节分组，匹配以本用例随机主题开头的所有编码地址。
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                topic.substring(0, topic.length() / 3 * 3).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (String token : List.of(topic, encoded)) {
            try (var cursor = redis.scan(ScanOptions.scanOptions().match("*" + token + "*").count(100).build())) {
                cursor.forEachRemaining(keys::add);
            }
        }
        try {
            // 同一用例中不同队列的键可能分属不同槽。
            keys.forEach(redis::delete);
        } finally {
            factory.destroy();
        }
    }
}
