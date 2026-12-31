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
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.math.BigDecimal;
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
            sender.send(topic, order, Map.of("tag", "tag"));
            sender.send(topic, "pattern-one", order);
            sender.send(topic, "not an order");
            await().atMost(timeout).until(() -> client.getStats().getConsumedCount() >= 6);
            assertThat(seen).hasSize(5).allSatisfy(m -> assertThat((Object) m.getPayload()).isEqualTo(order));
            assertThat(seen).anySatisfy(m -> {
                assertThat(m.getId()).isEqualTo(sent.getMessageId());
                assertThat(m.getHeaders()).containsEntry("biz", "甲");
            });
            assertThat(seen).anySatisfy(m -> assertThat(m.getHeaders()).containsEntry("tag", "tag"));
            assertThat(client.getStats().getFailedCount()).isOne();
            assertThat(client.getStats().getSuccessCount()).isEqualTo(5);
        } finally {
            client.stop();
            listeners.destroy();
        }
    }

    record Price(BigDecimal amount) {}

    private MessageHandler<Price> prices(CompletableFuture<Message<Price>> delivery) {
        return new MessageHandler<>() {
            public void handle(Message<Price> message) { delivery.complete(message); }
            public Class<Price> getMessageType() { return Price.class; }
        };
    }

    @Test
    void taggedAndOrdinaryDeliveriesHaveIdenticalDecimals() throws Exception {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.afterPropertiesSet();
        var pubSub = new RedisMessageConsumer<Price>(listeners, properties, serializer);
        var stream = this.<Price>typedConsumer();
        var ordinary = new CompletableFuture<Message<Price>>();
        var tagged = new CompletableFuture<Message<Price>>();
        var wildcard = new CompletableFuture<Message<Price>>();
        var streamed = new CompletableFuture<Message<Price>>();
        try {
            pubSub.subscribe(topic, prices(ordinary));
            pubSub.subscribeWithTag(topic, "ok", prices(tagged));
            pubSub.subscribeWithTag(topic, "*", prices(wildcard));
            pubSub.start();
            stream.subscribeWithTag(topic, "ok", prices(streamed));
            stream.start();
            var price = new Price(new BigDecimal("123456789012345.678900"));
            var message = Message.of(topic, null, "ok", price);
            var sender = new RedisMessageProducer<Price>(redis, properties, serializer);
            assertThat(sender.send(message).isSuccess()).isTrue();
            var legacy = Message.<Price>builder().topic(topic).headers(Map.of("tag", "ok")).payload(price).build();
            assertThat(new RedisStreamProducer<Price>(redis, properties, serializer).send(legacy).isSuccess()).isTrue();
            CompletableFuture.allOf(ordinary, tagged, wildcard, streamed).get(4, TimeUnit.SECONDS);
            assertThat(ordinary.join().getPayload()).isEqualTo(price);
            assertThat(tagged.join().getPayload()).isEqualTo(price);
            assertThat(wildcard.join().getPayload()).isEqualTo(price);
            assertThat(streamed.join().getPayload()).isEqualTo(price);
            assertThat(streamed.join().getId()).isEqualTo(legacy.getId());
            await().atMost(timeout).until(() -> pending() == 0);
        } finally {
            pubSub.stop();
            listeners.destroy();
        }
    }

    @Test
    void taggedChannelsUseEnvelopeNotQueueAndUnsubscribeIndependently() throws Exception {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.afterPropertiesSet();
        var client = new RedisMessageConsumer<String>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<String>(redis, properties, serializer);
        var received = new ConcurrentLinkedQueue<String>();
        try {
            client.subscribeWithTag(topic, "ok", handler(m -> received.add("replaced")));
            client.subscribeWithTag(topic, "ok", handler(m -> received.add("ok/" + m.getPayload())));
            client.subscribeWithTag(topic, "o*", handler(m -> received.add("literal/" + m.getPayload())));
            client.subscribeWithTag(topic, "*", handler(m -> received.add("all/" + m.getPayload())));
            client.subscribe(topic, "ok", handler(m -> received.add("queue/" + m.getPayload())));
            client.start();
            sender.send(Message.of(topic, null, "ok", "field"));
            sender.send(Message.of(topic, "ok", "other", "queued"));
            sender.send(Message.of(topic, null, "o*", "literal"));
            sender.send(topic, "plain");
            sender.send(Message.<String>builder().topic(topic).payload("legacy").tag(" ")
                    .headers(Map.of("tag", "ok")).build());
            sender.send(Message.<String>builder().topic(topic).payload("conflict").tag("other")
                    .headers(Map.of("tag", "ok")).build());
            await().atMost(timeout).untilAsserted(() -> assertThat(received).containsExactlyInAnyOrder(
                    "ok/field", "ok/legacy", "literal/literal", "all/field", "all/literal",
                    "all/plain", "all/legacy", "all/conflict", "queue/queued"));
            received.clear();
            client.unsubscribe(topic, "ok");
            sender.send(Message.of(topic, "ok", "ok", "cancelled"));
            sender.send(Message.of(topic, null, "ok", "still-tagged"));
            await().atMost(timeout).untilAsserted(() ->
                    assertThat(received).containsExactlyInAnyOrder("ok/still-tagged", "all/still-tagged"));
            client.subscribe(topic, "ok", handler(m -> received.add("queue/" + m.getPayload())));
            client.unsubscribe(topic);
            sender.send(Message.of(topic, null, "ok", "removed"));
            sender.send(Message.of(topic, "ok", "ok", "still-queued"));
            await().during(Duration.ofMillis(150)).atMost(timeout).untilAsserted(() ->
                    assertThat(received).containsExactlyInAnyOrder("ok/still-tagged", "all/still-tagged",
                            "queue/still-queued"));
        } finally {
            client.stop();
            listeners.destroy();
        }
    }

    @Test
    void groupsFilterBeforePayloadConversionAndOnlyMatchedMessagesNeedManualAck() {
        RedisStreamConsumer<Order> orders = typedConsumer();
        orders.getConfig().setAutoAck(false);
        orders.subscribeWithTag(topic, "ok", orders(seen::add));
        assertThatThrownBy(() -> orders.subscribeWithTag(topic, "other", orders(seen::add)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> orders.subscribe(topic, orders(seen::add)))
                .isInstanceOf(IllegalStateException.class);
        properties.getStream().setConsumerGroup("peer");
        var strings = consumer();
        var received = new ConcurrentLinkedQueue<String>();
        strings.subscribeWithTag(topic, "other", handler(m -> received.add(m.getPayload())));
        orders.start();
        strings.start();
        producer.send(Message.<String>builder().topic(topic).tag("other")
                .headers(Map.of("tag", "ok", "_disposition", "ack")).payload("different type").build());
        var actual = Message.of(topic, null, "ok", order);
        new RedisStreamProducer<Order>(redis, properties, serializer).send(actual);
        await().atMost(timeout).untilAsserted(() -> {
            assertThat(seen).hasSize(1);
            assertThat(received).containsExactly("different type");
            assertThat(redis.opsForStream().pending(key(), orders.getConsumerGroup()).getTotalPendingMessages()).isOne();
            assertThat(pending()).isZero();
            assertThat(orders.getStats().getSuccessCount()).isOne();
            assertThat(strings.getStats().getSuccessCount()).isOne();
        });
        var message = seen.remove();
        assertThat(message.getPayload()).isEqualTo(order);
        assertThat(message.getId()).isEqualTo(actual.getId());
        assertThat(message.getTag()).isEqualTo("ok");
        assertThat(orders.ack(message)).isTrue();
        assertThat(redis.opsForStream().pending(key(), orders.getConsumerGroup()).getTotalPendingMessages()).isZero();
        assertThat(orders.getStats().getFailedCount()).isZero();
        assertThat(strings.getStats().getFailedCount()).isZero();
        orders.unsubscribe(topic);
        orders.subscribeWithTag(topic, "*", orders(seen::add));
    }

    @Test
    void failedFilterAckIsRecoveredWithoutReportingBusinessSuccess() {
        var attempts = new ConcurrentLinkedQueue<Integer>();
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, listener, executor) {
            @Override
            public boolean ack(Message<String> message) {
                attempts.add(message.getRetryCount());
                return message.getRetryCount() > 0 && super.ack(message);
            }
        };
        consumers.add(client);
        client.getConfig().setAutoAck(false);
        client.getConfig().setConsumeTimeout(Duration.ofMillis(200));
        var calls = new ConcurrentLinkedQueue<String>();
        client.subscribeWithTag(topic, "ok", handler(m -> calls.add(m.getPayload())));
        client.start();
        producer.send(topic, "no tag");
        await().atMost(timeout).untilAsserted(() -> {
            assertThat(attempts).containsExactly(0, 1);
            assertThat(pending()).isZero();
        });
        assertThat(calls).isEmpty();
        assertThat(client.getStats().getSuccessCount()).isZero();
        assertThat(client.getStats().getFailedCount()).isOne();
    }

    @Test
    void malformedEnvelopeDoesNotCountAsAnExcludedTag() {
        RedisStreamConsumer<Order> client = typedConsumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(150));
        client.getConfig().setMaxRetries(0);
        client.subscribeWithTag(topic, "ok", orders(seen::add));
        client.start();
        redis.opsForStream().add(StreamRecords.newRecord().in(key()).ofObject("{}"));
        String failed = new StreamKeys(key()).failures(client.getConsumerGroup());
        await().atMost(timeout).untilAsserted(() -> {
            assertThat(redis.opsForStream().range(failed, Range.unbounded())).singleElement().satisfies(entry ->
                    assertThat(entry.getValue()).containsEntry("payload", "{}"));
            assertThat(pending()).isZero();
        });
        assertThat(seen).isEmpty();
        assertThat(client.getStats().getSuccessCount()).isZero();
    }

    @Test
    void taggedStreamRetriesOnlyFailedMatchingRecords() {
        RedisStreamConsumer<Order> client = typedConsumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(150));
        client.getConfig().setMaxRetries(1);
        client.subscribeWithTag(topic, "ok", orders(msg -> {
            seen.add(msg);
            if (msg.getRetryCount() == 0) {
                throw new IllegalStateException("首次处理失败");
            }
        }));
        client.start();
        var invalid = Message.of(topic, null, "ok", "invalid order");
        producer.send(invalid);
        new RedisStreamProducer<Order>(redis, properties, serializer).send(Message.of(topic, null, "ok", order));
        String failed = new StreamKeys(key()).failures(client.getConsumerGroup());
        await().atMost(timeout).untilAsserted(() -> {
            assertThat(client.getStats().getSuccessCount()).isOne();
            assertThat(pending()).isZero();
            assertThat(redis.opsForStream().range(failed, Range.unbounded())).singleElement().satisfies(entry ->
                    assertThat(entry.getValue()).containsEntry("messageId", invalid.getId())
                            .containsEntry("deliveries", "2"));
        });
        assertThat(seen).extracting(m -> m.getRetryCount()).containsExactly(0, 1);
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
