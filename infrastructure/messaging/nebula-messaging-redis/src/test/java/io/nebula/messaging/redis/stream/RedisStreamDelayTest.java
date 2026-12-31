package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.message.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisStreamDelayTest extends RedisFixture {
    @Test
    void failedPromotionRetainsOriginalUntilDestinationRecovers() throws Exception {
        var keys = new StreamKeys(key());
        var result = producer.sendDelayMessage(topic, "preserve", Duration.ofMillis(40));
        assertThat(result.isSuccess()).isTrue();
        redis.opsForValue().set(key(), "wrong type");
        Thread.sleep(80);
        assertThatThrownBy(() -> StreamDelay.promote(redis, keys, 10, 0)).isInstanceOf(RuntimeException.class);
        assertThat(redis.opsForZSet().size(keys.delayed())).isOne();
        assertThat(redis.opsForValue().get(key())).isEqualTo("wrong type");
        redis.delete(key());
        var client = consumer();
        var delivered = client.pullOne(topic, Duration.ofSeconds(1));
        assertThat(delivered.getId()).isEqualTo(result.getMessageId());
        assertThat(client.ack(delivered)).isTrue();
        assertThat(redis.opsForZSet().size(keys.delayed())).isZero();
        assertThat(redis.opsForStream().size(key())).isOne();
    }

    @Test
    void failureToEnqueueDoesNotPublishImmediately() {
        redis.opsForValue().set(new StreamKeys(key()).delayed(), "wrong type");
        var result = producer.sendDelayMessage(topic, "never early", Duration.ofMillis(100));
        assertThat(result.isSuccess()).isFalse();
        assertThat(redis.hasKey(key())).isFalse();
    }

    @Test
    void boundedPromotionRespectsMaxLengthAndTiedScores() throws Exception {
        var keys = new StreamKeys(key());
        for (int i = 0; i < 5; i++) {
            assertThat(producer.sendDelayMessage(topic, "same", Duration.ofMillis(20)).isSuccess()).isTrue();
        }
        var members = redis.opsForZSet().range(keys.delayed(), 0, -1);
        assertThat(members).hasSize(5);
        members.forEach(member -> redis.opsForZSet().add(keys.delayed(), member, 1));
        assertThat(StreamDelay.promote(redis, keys, 2, 3)).isZero();
        assertThat(redis.opsForZSet().size(keys.delayed())).isEqualTo(3);
        assertThat(redis.opsForStream().size(key())).isEqualTo(2);
        StreamDelay.promote(redis, keys, 5, 3);
        assertThat(redis.opsForZSet().size(keys.delayed())).isZero();
        assertThat(redis.opsForStream().size(key())).isEqualTo(3);
    }

    @Test
    void existingHashTagKeepsDelayedAndFailureKeysInSameSlot() {
        properties.setChannelPrefix("application:{tenant}:");
        var client = consumer();
        var result = producer.sendDelayMessage(topic, "tagged", Duration.ofMillis(35));
        assertThat(result.isSuccess()).isTrue();
        var message = client.pullOne(topic, Duration.ofSeconds(2));
        assertThat(message.getId()).isEqualTo(result.getMessageId());
        assertThat(client.nack(message, false)).isTrue();
        var keys = new StreamKeys(key());
        assertThat(redis.opsForStream().size(keys.failures(client.getConsumerGroup()))).isOne();
        assertThat(redis.opsForZSet().size(keys.delayed())).isZero();
    }

    @Test
    void zeroUsesNormalSendAndNegativeDelayIsRejected() {
        assertThatThrownBy(() -> producer.sendDelayMessage(topic, "a", "v", Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(producer.sendDelayMessage(topic, "v", Duration.ZERO).isSuccess()).isTrue();
        assertThat(redis.opsForStream().size(key())).isOne();
    }

    @Test
    void pullChecksDueTimeAndReturnsBusinessIdForQueuedMessage() {
        properties.getStream().setPollTimeout(2000);
        var client = consumer();
        long start = System.nanoTime();
        var result = producer.sendDelayMessage(topic, "a", "text", Duration.ofMillis(400));
        assertThat(result.isSuccess()).isTrue();
        assertThat(redis.opsForStream().size(key() + ":a")).isZero();
        assertThat(client.pullOne(topic + ":a", Duration.ofMillis(60))).isNull();
        assertThat(redis.opsForStream().size(key() + ":a")).isZero();
        var message = client.pullOne(topic + ":a", Duration.ofSeconds(2));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsed).isBetween(400L, 1500L);
        assertThat(message).isNotNull();
        assertThat(message.getId()).isEqualTo(result.getMessageId());
        assertThat(message.getHeaders().get("_recordId")).isNotEqualTo(result.getMessageId());
        assertThat(message.getQueue()).isEqualTo("a");
        assertThat(client.ack(message)).isTrue();
        assertThat(redis.hasKey(key())).isFalse();
    }

    @Test
    void twoPushConsumersRaceWithoutDuplicatingIdenticalBodies() {
        var one = consumer();
        var two = consumer();
        var seen = new ConcurrentLinkedQueue<Message<String>>();
        one.subscribe(topic, handler(seen::add));
        two.subscribe(topic, handler(seen::add));
        one.start();
        two.start();
        var ids = new ArrayList<String>();
        for (int i = 0; i < 18; i++) {
            ids.add(producer.sendDelayMessage(topic, "same", Duration.ofMillis(350)).getMessageId());
        }
        assertThat(redis.opsForStream().size(key())).isZero();
        await().atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(seen).extracting(Message::getId).containsExactlyInAnyOrderElementsOf(ids));
        assertThat(redis.opsForStream().size(key())).isEqualTo(18L);
    }

    @Test
    void stoppedAndUnsubscribedConsumersLeaveDueMessagesUntilNextPull() throws Exception {
        var client = consumer();
        var seen = new ConcurrentLinkedQueue<String>();
        client.subscribe(topic, handler(m -> seen.add(m.getId())));
        client.subscribe(topic, "a", handler(m -> seen.add(m.getId())));
        client.start();
        client.unsubscribe(topic, "a");
        producer.sendDelayMessage(topic, "a", "unsubscribed", Duration.ofMillis(120));
        Thread.sleep(230);
        assertThat(redis.opsForStream().size(key() + ":a")).isZero();
        client.stop();
        producer.sendDelayMessage(topic, "stopped", Duration.ofMillis(120));
        Thread.sleep(230);
        assertThat(redis.opsForStream().size(key())).isZero();
        assertThat(seen).isEmpty();
        var restarted = consumer();
        for (String name : List.of(topic, topic + ":a")) {
            var message = restarted.pullOne(name, Duration.ofMillis(500));
            assertThat(message).isNotNull();
            assertThat(restarted.ack(message)).isTrue();
        }
    }
}
