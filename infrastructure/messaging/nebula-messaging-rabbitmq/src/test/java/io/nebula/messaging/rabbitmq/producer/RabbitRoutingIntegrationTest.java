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

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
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
        consumer.stop();
        try (Connection ignored = connection) {
            for (String queue : List.of(a, b, vip, wildcard)) {
                admin.queueDelete(queue);
            }
            admin.exchangeDelete(topic);
        }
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
