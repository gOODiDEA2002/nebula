package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.producer.MessageProducer;
import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import io.nebula.messaging.redis.producer.RedisMessageProducer;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisQueueRoutingTest extends RedisFixture {
    private final ConcurrentLinkedQueue<String> seen = new ConcurrentLinkedQueue<>();

    @ParameterizedTest
    @ValueSource(strings = {"", "custom:"})
    void pubSubAddressesMatchSubscriptions(String prefix) throws Exception {
        properties.setChannelPrefix(prefix);
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.afterPropertiesSet();
        var consumer = new RedisMessageConsumer<String>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<String>(redis, properties, serializer);
        try {
            consumer.subscribe(topic, handler(m -> seen.add("topic/" + m.getPayload())));
            consumer.subscribe(topic, "a", handler(m -> seen.add("a/" + m.getQueue() + "/" + m.getPayload())));
            consumer.subscribe(topic, "b", handler(m -> seen.add("b/" + m.getQueue() + "/" + m.getPayload())));
            consumer.subscribePattern(topic + ":*", handler(m -> seen.add("pattern/" + m.getPayload())));
            consumer.start();
            publish(sender);
            await().atMost(Duration.ofSeconds(3)).until(() -> consumer.getStats().getConsumedCount() >= 4);
            consumer.unsubscribe(topic, "a");
            sender.send(topic, "a", "after");
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertThat(seen).containsExactlyInAnyOrder("topic/plain", "topic/blank", "a/a/first", "b/b/second",
                            "pattern/first", "pattern/second", "pattern/after"));
        } finally {
            consumer.stop();
            listeners.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "custom:"})
    void streamUsesSingleDestinationForPushAndCombinedNameForPull(String prefix) {
        properties.setChannelPrefix(prefix);
        var client = consumer();
        client.subscribe(topic, handler(m -> seen.add("topic/" + m.getPayload())));
        client.subscribe(topic, "a", handler(m -> seen.add("a/" + m.getQueue() + "/" + m.getPayload())));
        client.subscribe(topic, "b", handler(m -> seen.add("b/" + m.getQueue() + "/" + m.getPayload())));
        client.start();
        publish(producer);
        assertThat(redis.opsForStream().size(key())).isEqualTo(2);
        assertThat(redis.opsForStream().size(key() + ":a")).isOne();
        assertThat(redis.opsForStream().size(key() + ":b")).isOne();
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(seen).containsExactlyInAnyOrder("topic/plain", "topic/blank", "a/a/first", "b/b/second"));
        client.unsubscribe(topic, "a");
        await().atMost(Duration.ofSeconds(3)).until(() -> client.getStats().getProcessingCount() == 0);
        producer.send(topic, "a", "after");
        var next = client.pullOne(topic + ":a", Duration.ofMillis(500));
        assertThat(next).isNotNull();
        assertThat(next.getTopic()).isEqualTo(topic);
        assertThat(next.getQueue()).isEqualTo("a");
        assertThat(next.getPayload()).isEqualTo("after");
        assertThat(client.ack(next)).isTrue();
    }

    private void publish(MessageProducer<String> sender) {
        assertThat(sender.send(topic, "plain").isSuccess()).isTrue();
        assertThat(sender.send(topic, "  ", "blank").isSuccess()).isTrue();
        assertThat(sender.sendAsync(topic, "a", "first").join().isSuccess()).isTrue();
        sender.sendBatch(List.of(Message.<String>builder().topic(topic).queue("b").payload("second").build()));
    }
}
