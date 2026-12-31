package io.nebula.messaging.rabbitmq.delay;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.nebula.messaging.core.serializer.JsonMessageSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_RABBIT_PORT", matches = "[0-9]+")
class DelayMessageRoutingIntegrationTest {
    private static final Duration DELAY = Duration.ofSeconds(1);
    private final String topic = "test.delay." + UUID.randomUUID();
    private final String queue = topic + ".explicit";
    private final JsonMessageSerializer serializer = new JsonMessageSerializer();
    private Connection connection;
    private Channel admin;
    private DelayMessageProducer producer;

    @BeforeEach
    void connect() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(Integer.parseInt(System.getenv("NEBULA_TEST_RABBIT_PORT")));
        factory.setUsername(System.getenv("NEBULA_TEST_RABBIT_USER"));
        factory.setPassword(System.getenv("NEBULA_TEST_RABBIT_PASS"));
        connection = factory.newConnection();
        admin = connection.createChannel();
        producer = new DelayMessageProducer(connection, serializer);
    }

    @AfterEach
    void close() throws Exception {
        try (Connection ignored = connection) {
            for (String target : List.of(topic, queue)) {
                admin.queueDelete("nebula.delay.queue." + target + ".1000ms");
                admin.queueDelete(target);
            }
            admin.queueDelete(topic + ".all");
            admin.exchangeDelete("nebula.delay.exchange." + topic);
            admin.exchangeDelete(topic);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameNameQueueReceivesAfterTtlWithEitherStartOrder(boolean publishFirst) throws Exception {
        var received = new LinkedBlockingQueue<DelayMessageContext>();
        Channel listener = mock(Channel.class, delegatesTo(connection.createChannel()));
        Connection proxy = mock(Connection.class);
        when(proxy.createChannel()).thenReturn(listener);
        var consumer = new DelayMessageConsumer(proxy, serializer);
        DelayMessageConsumer.DelayMessageHandler<String> handle = (body, ctx) -> {
            assertThat(body).isEqualTo("order");
            received.add(ctx);
            if (ctx.getCurrentRetry() == 0) {
                throw new IllegalStateException("retry once");
            }
        };
        if (!publishFirst) {
            consumer.subscribe(topic, String.class, handle);
        }
        long start = System.nanoTime();
        var sent = producer.send(topic, "order", DELAY);
        assertThat(sent.isSuccess()).as(sent.getErrorMessage()).isTrue();
        if (publishFirst) {
            // 确认消息在没有监听器时已经到达最终队列。
            await().atMost(Duration.ofSeconds(8)).until(() -> admin.messageCount(topic) == 1);
            consumer.subscribe(topic, String.class, handle);
        } else {
            assertThat(received.poll(250, TimeUnit.MILLISECONDS)).isNull();
        }
        var first = received.poll(8, TimeUnit.SECONDS);
        assertThat(first).isNotNull();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(DELAY.minusMillis(50));
        var retry = received.poll(5, TimeUnit.SECONDS);
        assertThat(retry).isNotNull();
        assertThat(List.of(first, retry)).extracting(DelayMessageContext::getCurrentRetry).containsExactly(0, 1);
        for (var context : List.of(first, retry)) {
            assertThat(context.getOriginalTopic()).isEqualTo(topic);
            assertThat(context.getOriginalQueue()).isEqualTo(topic);
            assertThat(context.getMessageId()).isEqualTo(sent.getMessageId());
        }
        verify(listener, timeout(3000).times(2)).basicAck(anyLong(), eq(false));
        assertThat(received.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void repeatedBindingsDeliverOnceAndKeepExistingWildcardBinding() throws Exception {
        admin.exchangeDeclare(topic, "topic", true);
        admin.queueDeclare(topic + ".all", false, false, false, null);
        admin.queueBind(topic + ".all", topic, "#");
        assertThat(producer.sendBatch(List.of(
                DelayMessage.<String>builder().topic(topic).queue(queue).payload("one").delay(DELAY).build(),
                DelayMessage.<String>builder().topic(topic).queue(queue).payload("two").delay(DELAY).build()))
                .isAllSuccess()).isTrue();
        for (String target : List.of(queue, topic + ".all")) {
            await().atMost(Duration.ofSeconds(8)).until(() -> admin.messageCount(target) == 2);
            for (String expected : List.of("one", "two")) {
                var delivery = admin.basicGet(target, true);
                assertThat(delivery.getProps().getHeaders().get("x-delay-original-queue").toString()).isEqualTo(queue);
                assertThat(serializer.deserialize(delivery.getBody(), String.class)).isEqualTo(expected);
            }
            assertThat(admin.basicGet(target, true)).isNull();
        }
    }

    @Test
    void conflictingQueueIsNotReplaced() throws Exception {
        admin.queueDeclare(topic, false, false, false, null);
        admin.basicPublish("", topic, null, serializer.serialize("existing"));
        assertThat(producer.send(topic, "new", DELAY).isSuccess()).isFalse();
        assertThat(serializer.deserialize(admin.basicGet(topic, true).getBody(), String.class)).isEqualTo("existing");
        assertThat(admin.messageCount(topic)).isZero();
    }
}
