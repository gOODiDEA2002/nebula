package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.producer.MessageProducer;
import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import io.nebula.messaging.redis.producer.RedisMessageProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
        assertThat(redis.opsForStream().size(queueKey("a"))).isOne();
        assertThat(redis.opsForStream().size(queueKey("b"))).isOne();
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(seen).containsExactlyInAnyOrder("topic/plain", "topic/blank", "a/a/first", "b/b/second"));
        client.unsubscribe(topic, "a");
        await().atMost(Duration.ofSeconds(3)).until(() -> client.getStats().getProcessingCount() == 0);
        producer.send(topic, "a", "after");
        var next = client.pullOne(topic, "a", Duration.ofMillis(500));
        assertThat(next).isNotNull();
        assertThat(next.getTopic()).isEqualTo(topic);
        assertThat(next.getQueue()).isEqualTo("a");
        assertThat(next.getPayload()).isEqualTo("after");
        assertThat(client.ack(next)).isTrue();
    }

    @Test
    void pubSubChecksEnvelopeBeforeConvertingPayloadAndFilteringTags() throws Exception {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.afterPropertiesSet();
        var consumer = new RedisMessageConsumer<String>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<Object>(redis, properties, serializer);
        String literal = topic + ":q";
        try {
            consumer.subscribe(literal, handler(m -> seen.add("topic/" + m.getPayload())));
            consumer.subscribeWithTag(literal, "*", handler(m -> seen.add("tag/" + m.getPayload())));
            consumer.listen(literal, false, String.class, m -> seen.add("listen/" + m.getPayload()));
            consumer.listen(topic + ":*", true, Object.class, m -> seen.add("pattern/" + m.getQueue()));
            consumer.start();
            sender.send(topic, "q", List.of("other type"));
            sender.send(literal, "plain");
            await().atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                    assertThat(seen).containsExactlyInAnyOrder("topic/plain", "tag/plain", "listen/plain",
                            "pattern/q", "pattern/null"));
            assertThat(consumer.getStats().getFailedCount()).isZero();
        } finally {
            consumer.stop();
            listeners.destroy();
        }
    }

    @Test
    void explicitPullsIsolateBothPartsAndLeaveMixedLegacyStreamIntact() {
        var client = consumer();
        String literal = topic + ":甲:乙";
        String legacy = key() + ":甲:乙";
        String group = client.getConsumerGroup();
        var streams = redis.opsForStream();
        streams.add(StreamRecords.newRecord().in(legacy).ofObject(serializer.serialize(Message.of(literal, "plain"))));
        streams.add(StreamRecords.newRecord().in(legacy).ofObject(serializer.serialize(Message.of(topic, "甲:乙", null, "queued"))));
        streams.createGroup(legacy, ReadOffset.from("0-0"), group);
        var wait = Duration.ofSeconds(2);
        assertThatThrownBy(() -> client.pull(literal, 2, wait)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.pullOne(literal, wait)).hasMessageContaining("queue");
        assertThat(client.pullAsync(literal, 2, wait)).isCompletedExceptionally();
        producer.send(literal, "literal");
        producer.send(topic, "甲:乙", "first");
        producer.sendDelayMessage(topic + ":甲", "乙", "second", Duration.ofMillis(40));
        var first = client.pullOne(topic, "甲:乙", wait);
        var second = client.pullAsync(topic + ":甲", "乙", 1, wait).join().getFirst();
        var plain = client.pull(literal, null, 1, wait).getFirst();
        assertThat(first.getPayload()).isEqualTo("first");
        assertThat(second.getPayload()).isEqualTo("second");
        assertThat(plain.getPayload()).isEqualTo("literal");
        assertThat(client.ack(plain)).isTrue();
        assertThat(client.ack(second)).isTrue();
        assertThat(client.nack(first, false)).isTrue();
        var keys = new StreamKeys(queueKey("甲:乙"));
        assertThat(streams.size(keys.failures(group))).isOne();
        assertThat(redis.hasKey(keys.boundary(group))).isTrue();
        assertThat(streams.size(legacy)).isEqualTo(2);
        assertThat(streams.pending(legacy, group).getTotalPendingMessages()).isZero();
        assertThat(streams.groups(legacy).get(0).lastDeliveredId()).isEqualTo("0-0");
        assertThat(redis.hasKey(new StreamKeys(legacy).boundary(group))).isFalse();
    }

    private void publish(MessageProducer<String> sender) {
        assertThat(sender.send(topic, "plain").isSuccess()).isTrue();
        assertThat(sender.send(topic, "  ", "blank").isSuccess()).isTrue();
        assertThat(sender.sendAsync(topic, "a", "first").join().isSuccess()).isTrue();
        sender.sendBatch(List.of(Message.<String>builder().topic(topic).queue("b").payload("second").build()));
    }
}
