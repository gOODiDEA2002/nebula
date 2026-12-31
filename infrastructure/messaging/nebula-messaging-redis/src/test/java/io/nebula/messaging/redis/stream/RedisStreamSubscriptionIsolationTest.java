package io.nebula.messaging.redis.stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisStreamSubscriptionIsolationTest extends RedisFixture {
    private static final Duration WAIT = Duration.ofSeconds(4);

    @Test
    void literalAndQueuedTopicsDoNotReplaceOrReadEachOther() {
        var client = consumer();
        var seen = new LinkedBlockingQueue<String>();
        client.subscribe(topic + ":q", handler(m -> seen.add("literal/" + m.getPayload())));
        client.subscribe(topic, "q", handler(m -> seen.add("queue/" + m.getPayload())));
        client.start();
        producer.send(topic + ":q", "plain");
        producer.send(topic, "q", "queued");
        await().atMost(WAIT).untilAsserted(() ->
                assertThat(seen).containsExactlyInAnyOrder("literal/plain", "queue/queued"));
        client.unsubscribe(topic, "q");
        producer.send(topic + ":q", "next");
        await().atMost(WAIT).untilAsserted(() -> assertThat(seen).contains("literal/next"));
    }

    @Test
    void releasedDeliveryWaitsForCurrentCallbackWithoutClaiming() throws Exception {
        var old = consumer();
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofSeconds(10));
        producer.send(topic, "old");
        var pending = old.pullOne(topic, WAIT);
        var release = new CountDownLatch(1);
        var seen = new LinkedBlockingQueue<String>();
        client.subscribe(topic, handler(m -> {
            seen.add(m.getPayload());
            if ("new".equals(m.getPayload())) {
                block(release);
            }
        }));
        client.subscribe(topic + "-other", handler(m -> seen.add(m.getPayload())));
        client.start();
        try {
            producer.send(topic, "new");
            assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("new");
            assertThat(old.nack(pending, true)).isTrue();
            producer.send(topic + "-other", "other");
            assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("other");
            assertThat(seen.poll(400, TimeUnit.MILLISECONDS)).isNull();
            assertThat(redis.opsForStream().pending(key(), client.getConsumerGroup())
                    .getPendingMessagesPerConsumer().get(client.getConsumerName())).isOne();
        } finally {
            release.countDown();
        }
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("old");
        await().atMost(WAIT).until(() -> redis.opsForStream().pending(key(), client.getConsumerGroup())
                .getTotalPendingMessages() == 0);
    }

    @Test
    void blockedRetryAllowsPromotionButDoesNotClaimNewMessages() throws Exception {
        var original = consumer();
        producer.send(topic, "old");
        assertThat(original.nack(original.pullOne(topic, WAIT), true)).isTrue();
        var client = consumer();
        var release = new CountDownLatch(1);
        var seen = new LinkedBlockingQueue<String>();
        client.subscribe(topic, handler(m -> {
            seen.add(m.getPayload());
            if ("old".equals(m.getPayload())) {
                block(release);
            }
        }));
        client.start();
        try {
            assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("old");
            producer.send(topic, "new");
            producer.sendDelayMessage(topic, "delayed", Duration.ofMillis(80));
            await().atMost(Duration.ofSeconds(2)).until(() -> redis.opsForStream().size(key()) == 3);
            assertThat(seen).isEmpty();
            assertThat(redis.opsForStream().pending(key(), client.getConsumerGroup()).getTotalPendingMessages())
                    .isOne();
        } finally {
            release.countDown();
        }
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("new");
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("delayed");
        await().atMost(WAIT).until(() -> redis.opsForStream().pending(key(), client.getConsumerGroup())
                .getTotalPendingMessages() == 0);
    }

    private static void block(CountDownLatch release) {
        try {
            if (!release.await(8, TimeUnit.SECONDS)) {
                throw new AssertionError("未收到释放信号");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
