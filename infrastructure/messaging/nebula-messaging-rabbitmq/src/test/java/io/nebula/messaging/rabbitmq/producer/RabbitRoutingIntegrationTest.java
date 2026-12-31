package io.nebula.messaging.rabbitmq.producer;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.consumer.SubscriptionAwareConsumer.Subscription;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.serializer.JsonMessageSerializer;
import io.nebula.messaging.rabbitmq.consumer.RabbitMQMessageConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_RABBIT_PORT", matches = "[0-9]+")
class RabbitRoutingIntegrationTest {
    private final String topic = "test." + UUID.randomUUID();
    private final String a = topic + ".a";
    private final String b = topic + ".b";
    private final String vip = topic + "_vip";
    private final String wildcard = topic + ".all";
    private final JsonMessageSerializer serializer = new JsonMessageSerializer();
    private Connection connection;
    private Channel admin;
    private RabbitMQMessageProducer<String> producer;
    private RabbitMQMessageConsumer consumer;

    @BeforeEach
    void open() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(Integer.parseInt(System.getenv("NEBULA_TEST_RABBIT_PORT")));
        factory.setUsername(System.getenv("NEBULA_TEST_RABBIT_USER"));
        factory.setPassword(System.getenv("NEBULA_TEST_RABBIT_PASS"));
        connection = factory.newConnection();
        admin = connection.createChannel();
        admin.exchangeDeclare(topic, "topic", true);
        producer = new RabbitMQMessageProducer<>(connection, serializer, null);
        consumer = new RabbitMQMessageConsumer(connection, serializer, null);
    }

    @AfterEach
    void close() throws Exception {
        producer.close();
        consumer.stop();
        try (Connection ignored = connection) {
            for (String queue : List.of(a, b, vip, wildcard)) {
                admin.queueDelete(queue);
            }
            admin.exchangeDelete(topic);
        }
    }

    @Test
    void batchPreservesRoutesResultsAndIds() throws Exception {
        bind(a, topic);
        bind(b, topic);
        bind(vip, "vip");
        var batch = producer.sendBatch(List.of(Message.of(topic, "broadcast"),
                Message.of(" ", "invalid"), Message.of(topic, a, "direct"),
                Message.of(topic, null, "vip", "tagged")));
        assertThat(batch.getSuccessCount()).isEqualTo(3);
        assertThat(batch.getFailedResults()).containsExactly(batch.getResults().get(1));
        assertThat(producer.getStats().getSentCount()).isEqualTo(4);
        assertThat(producer.getStats().getFailedCount()).isOne();
        assertThat(admin.basicGet(a, true).getProps().getMessageId()).isEqualTo(batch.getResults().get(0).getMessageId());
        assertThat(admin.basicGet(a, true).getProps().getMessageId()).isEqualTo(batch.getResults().get(2).getMessageId());
        assertBodies(a);
        assertBodies(b, "broadcast");
        assertBodies(vip, "tagged");
    }

    @Test
    void compareBatchAndEquivalentSingleSends() throws Exception {
        bind(a, topic);
        Connection counting = mock(Connection.class, delegatesTo(connection));
        AtomicInteger channels = new AtomicInteger();
        doAnswer(call -> {
            channels.incrementAndGet();
            return connection.createChannel();
        }).when(counting).createChannel();
        producer = new RabbitMQMessageProducer<>(counting, serializer, null);
        var messages = IntStream.range(0, 100).mapToObj(i ->
                Message.of(topic, i % 2 == 0 ? a : null, "item-" + i)).toList();
        producer.send(topic, a, "warmup");
        assertBodies(a, "warmup");
        channels.set(0);
        for (String mode : List.of("single", "batch")) {
            long start = System.nanoTime();
            var results = mode.equals("batch") ? producer.sendBatch(messages).getResults()
                    : messages.stream().map(producer::send).toList();
            long elapsed = System.nanoTime() - start;
            assertThat(results).hasSize(messages.size()).allMatch(r -> r.isSuccess());
            int opened = channels.getAndSet(0);
            assertThat(opened).isEqualTo(messages.size());
            for (int i = 0; i < messages.size(); i++) {
                var received = admin.basicGet(a, true);
                assertThat(received.getProps().getMessageId()).isEqualTo(results.get(i).getMessageId());
                assertThat(serializer.deserialize(received.getBody(), String.class)).isEqualTo(messages.get(i).getPayload());
            }
            assertBodies(a);
            System.out.printf("RabbitMQ %s: messages=%d channels=%d elapsedMs=%.3f%n",
                    mode, results.size(), opened, elapsed / 1_000_000.0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void orderedPublishesReuseOneChannelAndPreserveSequence(boolean direct) throws Exception {
        bind(a, topic);
        bind(b, topic);
        Connection counting = mock(Connection.class, delegatesTo(connection));
        List<Channel> channels = new ArrayList<>();
        doAnswer(call -> {
            Channel channel = connection.createChannel();
            channels.add(channel);
            return channel;
        }).when(counting).createChannel();
        producer = new RabbitMQMessageProducer<>(counting, serializer, null);
        String[] sequence = IntStream.range(0, 1000).mapToObj(Integer::toString).toArray(String[]::new);
        for (String item : sequence) {
            var result = direct ? producer.sendOrderedMessage(topic, a, item, "same")
                    : producer.sendOrderedMessage(topic, item, "same");
            assertThat(result.isSuccess()).as("item=%s error=%s", item, result.getErrorMessage()).isTrue();
        }
        assertThat(channels).hasSize(1);
        producer.stop();
        assertThat(channels.getFirst().isOpen()).isFalse();
        assertBodies(a, sequence);
        assertBodies(b, direct ? new String[0] : sequence);
    }

    @Test
    void delayedFirstPublishDoesNotLetSecondOvertakeIt() throws Exception {
        bind(a, topic);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        Channel actual = connection.createChannel();
        Channel paused = mock(Channel.class, delegatesTo(actual));
        doAnswer(call -> {
            firstEntered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            actual.basicPublish("", a, true, call.getArgument(3), call.getArgument(4));
            return null;
        }).when(paused).basicPublish(eq(""), eq(a), eq(true), any(), any());
        Connection proxy = mock(Connection.class, delegatesTo(connection));
        doReturn(paused).doAnswer(call -> connection.createChannel()).when(proxy).createChannel();
        producer = new RabbitMQMessageProducer<>(proxy, serializer, null);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> producer.sendOrderedMessage(topic, a, "first", "shard"));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(() -> {
                secondStarted.countDown();
                return producer.sendOrderedMessage("another.topic", a, "second", "shard");
            });
            try {
                assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> second.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                assertBodies(a);
                verify(proxy).createChannel();
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(second.get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        assertBodies(a, "first", "second");
    }

    @Test
    void mandatoryOrderedTopicReportsReturnBeforePositiveConfirm() throws Exception {
        var result = producer.sendOrderedMessage(topic, "missing", "key");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("NO_ROUTE");
        bind(a, topic);
        assertThat(producer.sendOrderedMessage(topic, "next", "key").isSuccess()).isTrue();
        assertBodies(a, "next");
    }

    @Test
    void directRoutingBypassesOldBindingsAndWildcards() throws Exception {
        bind(a, topic);
        bind(b, topic);
        bind(vip, "vip");
        bind(wildcard, "#");
        assertThat(producer.send(topic, a, "A").isSuccess()).isTrue();
        assertThat(producer.sendAsync(topic, b, "B").join().isSuccess()).isTrue();
        assertThat(producer.send(Message.<String>builder().topic(topic).tag("vip").queue(a).payload("onlyA").build())
                .isSuccess()).isTrue();
        assertThat(producer.send(topic, "all").isSuccess()).isTrue();
        assertThat(producer.sendOrderedMessage(topic, "ordered", "shard").isSuccess()).isTrue();
        assertThat(producer.send(Message.<String>builder().topic(topic).tag("vip").payload("tag").build())
                .isSuccess()).isTrue();
        assertBodies(a, "A", "onlyA", "all", "ordered");
        assertBodies(b, "B", "all", "ordered");
        assertBodies(vip, "tag");
        assertBodies(wildcard, "all", "ordered", "tag");
    }

    @Test
    void returnWhenQueueDisappearsBetweenDeclareAndPublish() throws Exception {
        Channel client = connection.createChannel();
        Channel deleting = mock(Channel.class, delegatesTo(client));
        doAnswer(call -> {
            admin.queueDelete(a);
            client.basicPublish("", a, true, call.getArgument(3), call.getArgument(4));
            return null;
        }).when(deleting).basicPublish(eq(""), eq(a), eq(true), any(), any());
        Connection proxy = mock(Connection.class);
        when(proxy.createChannel()).thenReturn(deleting);
        var result = new RabbitMQMessageProducer<String>(proxy, serializer, null).send(topic, a, "gone");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("NO_ROUTE");
    }

    @Test
    void beforeSubscriptionAndExplicitTagQueueKeepMetadata() throws Exception {
        var received = new LinkedBlockingQueue<Message<Object>>();
        assertThat(producer.send(Message.<String>builder().topic(topic).queue(a).tag("vip")
                .headers(Map.of("trace", "id")).payload("early").build()).isSuccess()).isTrue();
        consumer.subscribe(new Subscription(topic, a, "vip", false), handler(received::add));
        var early = received.poll(3, TimeUnit.SECONDS);
        assertThat(early).isNotNull();
        assertThat(early.getQueue()).isEqualTo(a);
        assertThat(early.getTag()).isEqualTo("vip");
        assertThat(early.getHeaders()).containsEntry("trace", "id");
        assertThat(producer.send(topic, "ordinary").isSuccess()).isTrue();
        assertThat(producer.send(Message.<String>builder().topic(topic).tag("vip").payload("tagged").build())
                .isSuccess()).isTrue();
        assertThat(received.poll(3, TimeUnit.SECONDS).getPayload()).isEqualTo("tagged");
        consumer.stop();
        assertBodies(a);
    }

    @ParameterizedTest
    @ValueSource(strings = {"manualFirst", "autoFirst", "concurrent"})
    void autoAndManualSubscriptionsStayIndependent(String order) throws Exception {
        var manual = new AtomicInteger();
        var automatic = new AtomicInteger();
        Runnable registerManual = () -> consumer.subscribe(new Subscription(topic, a, null, false),
                handler(message -> {
                    if (manual.incrementAndGet() == 1) {
                        throw new IllegalStateException("首次失败");
                    }
                }));
        Runnable registerAutomatic = () -> consumer.subscribe(new Subscription(topic, null, "vip", true),
                handler(message -> {
                    if (automatic.incrementAndGet() == 1) {
                        throw new IllegalStateException("自动确认不重投");
                    }
                }));
        switch (order) {
            case "manualFirst" -> { registerManual.run(); registerAutomatic.run(); }
            case "autoFirst" -> { registerAutomatic.run(); registerManual.run(); }
            default -> CompletableFuture.allOf(CompletableFuture.runAsync(registerManual),
                    CompletableFuture.runAsync(registerAutomatic)).get(5, TimeUnit.SECONDS);
        }
        consumer.getConfig().setAutoAck(true);
        assertThat(producer.send(topic, a, "retry").isSuccess()).isTrue();
        assertThat(producer.send(topic, vip, "once").isSuccess()).isTrue();
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .until(() -> consumer.getStats().getFailedCount() == 2 && consumer.getStats().getSuccessCount() == 1);
        consumer.getConfig().setAutoAck(false);
        assertThat(producer.send(topic, a, "later").isSuccess()).isTrue();
        assertThat(producer.send(topic, vip, "later").isSuccess()).isTrue();
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .until(() -> consumer.getStats().getSuccessCount() == 3);
        assertThat(manual.get()).isEqualTo(3);
        assertThat(automatic.get()).isEqualTo(2);
        assertThat(admin.consumerCount(a)).isOne();
        assertThat(admin.consumerCount(vip)).isOne();
        consumer.stop();
        // 关闭通道后，遗漏的手动确认会重新入队。
        assertBodies(a);
        assertBodies(vip);
    }

    private MessageHandler<Object> handler(Consumer<Message<Object>> action) {
        return new MessageHandler<>() {
            public void handle(Message<Object> message) { action.accept(message); }
            public Class<Object> getMessageType() { return Object.class; }
        };
    }

    private void bind(String queue, String key) throws Exception {
        admin.queueDeclare(queue, true, false, false, null);
        admin.queueBind(queue, topic, key);
    }

    private void assertBodies(String queue, String... expected) throws Exception {
        for (String value : expected) {
            var response = admin.basicGet(queue, true);
            assertThat(response).as("queue=%s, expected=%s", queue, value).isNotNull();
            assertThat(serializer.deserialize(response.getBody(), String.class)).isEqualTo(value);
        }
        assertThat(admin.basicGet(queue, true)).isNull();
    }
}
