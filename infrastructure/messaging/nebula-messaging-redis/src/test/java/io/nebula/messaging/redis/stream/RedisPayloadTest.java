package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.annotation.MessageHandlerProcessor;
import io.nebula.messaging.core.annotation.MessageListener;
import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.manager.MessageManager;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.annotation.RedisMessageHandler;
import io.nebula.messaging.redis.annotation.RedisMessageHandlerProcessor;
import io.nebula.messaging.redis.config.RedisMessagingAutoConfiguration;
import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import io.nebula.messaging.redis.producer.RedisMessageProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisPayloadTest extends RedisFixture {

    record Order(int number, String name) {}
    private final Order order = new Order(42, "订单");
    private final Duration timeout = Duration.ofSeconds(4);
    private final ConcurrentLinkedQueue<Message<Order>> seen = new ConcurrentLinkedQueue<>();

    private MessageHandler<Order> orders(Consumer<Message<Order>> callback) {
        return new MessageHandler<>() {
            public void handle(Message<Order> message) { callback.accept(message); }
            public Class<Order> getMessageType() { return Order.class; }
        };
    }

    @Test
    void destroyingBuiltInContainerReleasesItsListenerThreads() throws Exception {
        var listeners = new RedisMessagingAutoConfiguration(properties).redisMessageListenerContainer(factory);
        var delivery = new CompletableFuture<Thread>();
        Thread worker;
        listeners.afterPropertiesSet();
        try {
            listeners.addMessageListener((message, pattern) -> delivery.complete(Thread.currentThread()),
                    new ChannelTopic(topic));
            listeners.start();
            redis.convertAndSend(topic, "test");
            worker = delivery.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            listeners.destroy();
        }
        assertThat(worker.join(timeout)).as("Redis 消息监听线程应随容器一起退出").isTrue();
    }

    @Test
    void pubSubUsesEachLocalDeclarationAndRejectsBadPayloads() throws Exception {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.afterPropertiesSet();
        var client = new RedisMessageConsumer<Order>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<Object>(redis, properties, serializer);
        try {
            client.subscribe(topic, orders(seen::add));
            client.subscribe(topic, "queue", orders(seen::add));
            client.subscribeWithTag(topic, "tag", orders(seen::add));
            client.subscribePattern(topic + ":pattern*", orders(seen::add));
            client.start();
            var sent = sender.send(topic, order, Map.of("biz", "甲", "payloadType", "java.lang.String"));
            sender.send(topic, "queue", order);
            sender.send(topic, "tag", order, Map.of("tag", "tag"));
            sender.send(topic, "pattern-one", order);
            sender.send(topic, "not an order");
            await().atMost(timeout).until(() -> client.getStats().getConsumedCount() >= 5);
            assertThat(seen).hasSize(4).allSatisfy(m -> assertThat((Object) m.getPayload()).isEqualTo(order));
            assertThat(seen).anySatisfy(m -> {
                assertThat(m.getId()).isEqualTo(sent.getMessageId());
                assertThat(m.getHeaders()).containsEntry("biz", "甲");
            });
            assertThat(seen).anySatisfy(m -> assertThat(m.getHeaders()).containsEntry("tag", "tag"));
            assertThat(client.getStats().getFailedCount()).isOne();
            assertThat(client.getStats().getSuccessCount()).isEqualTo(4);
        } finally {
            client.stop();
            listeners.destroy();
        }
    }

    @Test
    void redisAndCoreAnnotationsResolveBusinessTypes() throws Exception {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.afterPropertiesSet();
        properties.setChannelPrefix(topic + ":");
        var client = new RedisMessageConsumer<Object>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<Order>(redis, properties, serializer);
        var received = new ConcurrentLinkedQueue<Object>();
        class Handlers {
            @RedisMessageHandler(channel = "direct") void direct(Order value) { received.add(value); }
            @RedisMessageHandler(pattern = "wrapped*") void wrapped(Message<Order> msg) { received.add(msg.getPayload()); }
            @RedisMessageHandler(channel = "override", payloadType = Order.class)
            void explicit(Object value) { received.add(value); }
            @MessageListener(topic = "standard", queue = "in") void standard(Message<Order> msg) {
                received.add(msg.getPayload());
            }
        }
        try {
            var bean = new Handlers();
            new RedisMessageHandlerProcessor(client, Runnable::run).postProcessAfterInitialization(bean, "handler");
            MessageManager manager = mock(MessageManager.class);
            when(manager.getConsumer()).thenReturn(client);
            new MessageHandlerProcessor(manager).postProcessAfterInitialization(bean, "handler");
            client.start();
            sender.send("direct", order);
            sender.send("wrapped1", order);
            sender.send("override", order);
            sender.send("standard", "in", order);
            await().atMost(timeout).untilAsserted(() -> assertThat(received).containsExactly(order, order, order, order));
        } finally {
            client.stop();
            listeners.destroy();
        }
    }

    @Test
    void delayedPushAndClaimRestoreTypeAndReplaceUntrustedReceipts() {
        RedisStreamConsumer<Order> first = typedConsumer();
        first.getConfig().setAutoAck(false);
        first.subscribeWithTag(topic, "ok", orders(seen::add));
        first.start();
        var sender = new RedisStreamProducer<Order>(redis, properties, serializer);
        sender.send(Message.<Order>builder().topic(topic).payload(order)
                .headers(Map.of("tag", "ok", "biz", "甲", "_deliveryCount", "40", "_disposition", "ack")).build());
        await().atMost(timeout).until(() -> seen.size() == 1);
        first.stop();
        var original = seen.remove();
        assertThat((Object) original.getPayload()).isEqualTo(order);
        assertThat(original.getHeaders()).containsEntry("_deliveryCount", "1").doesNotContainKey("_disposition");
        assertThat(pending()).isOne();
        RedisStreamConsumer<Order> peer = typedConsumer();
        peer.getConfig().setConsumeTimeout(Duration.ofMillis(200));
        peer.getConfig().setAutoAck(false);
        peer.subscribe(topic, orders(seen::add));
        peer.start();
        await().atMost(timeout).until(() -> !seen.isEmpty());
        var claimed = seen.remove();
        assertThat((Object) claimed.getPayload()).isEqualTo(order);
        assertThat(claimed.getRetryCount()).isOne();
        assertThat(claimed.getId()).isEqualTo(original.getId());
        assertThat(claimed.getHeaders()).containsEntry("_deliveryCount", "2")
                .containsEntry("_consumerGroup", peer.getConsumerGroup()).containsEntry("_streamKey", key())
                .containsEntry("_consumerName", peer.getConsumerName()).containsEntry("biz", "甲")
                .containsEntry("_recordId", original.getHeaders().get("_recordId"));
        assertThat(first.ack(original)).isFalse();
        assertThat(peer.ack(claimed)).isTrue();
        peer.getConfig().setAutoAck(true);
        sender.sendDelayMessage(topic, order, Duration.ofMillis(50));
        await().atMost(timeout).until(() -> seen.size() == 1 && pending() == 0);
        assertThat((Object) seen.remove().getPayload()).isEqualTo(order);
    }

    @Test
    void invalidTypeStaysPendingUntilTheOriginalBodyReachesTheFailureStream() {
        RedisStreamConsumer<Order> client = typedConsumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(130));
        client.getConfig().setMaxRetries(1);
        String failed = new StreamKeys(key()).failures(client.getConsumerGroup());
        redis.opsForValue().set(failed, "wrong type");
        client.subscribe(topic, orders(seen::add));
        client.start();
        var invalid = Message.<String>builder().topic(topic).payload("not an order").maxRetryCount(1).build();
        producer.send(invalid);
        await().atMost(timeout).until(() -> client.getStats().getFailedCount() >= 2);
        await().during(Duration.ofMillis(250)).atMost(timeout).until(() -> pending() == 1);
        assertThat(seen).isEmpty();
        redis.delete(failed);
        await().atMost(timeout).until(() -> pending() == 0);
        assertThat(redis.opsForStream().range(failed, Range.unbounded())).singleElement().satisfies(entry ->
                assertThat(entry.getValue()).containsEntry("deliveries", "2")
                        .containsEntry("reason", "retries_exhausted").containsEntry("messageId", invalid.getId())
                        .containsEntry("payload", serializer.serialize(invalid)));
        assertThat(client.getStats().getSuccessCount()).isZero();
        assertThat(seen).isEmpty();
    }

    @Test
    void untypedPullKeepsTheGenericPayload() {
        RedisStreamConsumer<Object> client = typedConsumer();
        new RedisStreamProducer<>(redis, properties, serializer).send(topic, order);
        var message = client.pullOne(topic, timeout);
        assertThat(message.getPayload()).isEqualTo(Map.of("number", 42, "name", "订单"));
        assertThat(client.ack(message)).isTrue();
    }

    private long pending() {
        return redis.opsForStream().pending(key(), properties.getStream().getConsumerGroup()).getTotalPendingMessages();
    }
}
