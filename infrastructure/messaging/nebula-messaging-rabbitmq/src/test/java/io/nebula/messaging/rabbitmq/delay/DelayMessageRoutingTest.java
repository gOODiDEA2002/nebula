package io.nebula.messaging.rabbitmq.delay;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.CancelCallback;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.DeliverCallback;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Envelope;
import io.nebula.messaging.core.serializer.JsonMessageSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DelayMessageRoutingTest {
    private final Connection connection = mock(Connection.class);
    private final Channel channel = mock(Channel.class);
    private final JsonMessageSerializer serializer = new JsonMessageSerializer();
    private final DelayMessageProducer producer = new DelayMessageProducer(connection, serializer);
    private static final Duration DELAY = Duration.ofSeconds(1);
    private static final String TOPIC = "order.timeout";

    @BeforeEach
    void connect() throws IOException {
        when(connection.createChannel()).thenReturn(channel);
    }

    @Test
    void omittedQueueIsBoundBeforePublishingAndIncludedInHeaders() throws Exception {
        assertThat(producer.send(TOPIC, "order", DELAY).isSuccess()).isTrue();

        var properties = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        var order = inOrder(channel);
        order.verify(channel).exchangeDeclare(TOPIC, "topic", true, false, null);
        order.verify(channel).queueDeclare(TOPIC, true, false, false, null);
        order.verify(channel).queueBind(TOPIC, TOPIC, TOPIC);
        String delayQueue = "nebula.delay.queue." + TOPIC + ".1000ms";
        order.verify(channel).queueDeclare(eq(delayQueue), eq(true), eq(false), eq(false), eq(Map.of(
                "x-message-ttl", 1000L,
                "x-dead-letter-exchange", TOPIC,
                "x-dead-letter-routing-key", TOPIC)));
        order.verify(channel).basicPublish(eq("nebula.delay.exchange." + TOPIC), eq(delayQueue),
                properties.capture(), any(byte[].class));
        assertThat(properties.getValue().getHeaders())
                .containsEntry("x-delay-original-topic", TOPIC)
                .containsEntry("x-delay-original-queue", TOPIC);
    }

    @Test
    void explicitQueueAndBatchUseSameTargetForBindingAndRoute() throws Exception {
        producer.sendBatch(java.util.List.of(
                DelayMessage.<String>builder().topic(TOPIC).payload("a").delay(DELAY).build(),
                DelayMessage.<String>builder().topic(TOPIC).queue("custom").payload("b").delay(DELAY).build()));
        verify(channel).queueBind(TOPIC, TOPIC, TOPIC);
        verify(channel).queueBind("custom", TOPIC, "custom");
        verify(channel).basicPublish(eq("nebula.delay.exchange." + TOPIC),
                eq("nebula.delay.queue.custom.1000ms"),
                argThat(p -> "custom".equals(p.getHeaders().get("x-delay-original-queue"))), any());
    }

    @Test
    void invalidRoutingNamesFailBeforeOpeningChannel() {
        assertThatIllegalArgumentException().isThrownBy(() -> producer.send(null, "value", DELAY));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.send("  ", "value", DELAY));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.send(TOPIC, " ", "value", DELAY));
        verifyNoInteractions(connection);
    }

    @Test
    void targetBindingFailurePreventsPublishing() throws Exception {
        when(channel.queueBind(TOPIC, TOPIC, TOPIC)).thenThrow(new IOException("access denied"));
        var result = producer.send(TOPIC, "order", DELAY);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("access denied");
        verify(channel, never()).basicPublish(anyString(), anyString(), any(), any());
    }

    @Test
    void legacyMessagesWithoutQueueUseOriginalTopicInContextAndRetry() throws Exception {
        var callback = ArgumentCaptor.forClass(DeliverCallback.class);
        when(channel.basicConsume(eq(TOPIC), eq(false), callback.capture(), any(CancelCallback.class)))
                .thenReturn("consumer");
        var received = new AtomicReference<DelayMessageContext>();
        new DelayMessageConsumer(connection, serializer).subscribe(TOPIC, String.class, (body, context) -> {
            received.set(context);
            throw new IllegalStateException("first attempt");
        });

        var headers = Map.<String, Object>of("x-delay-original-topic", TOPIC);
        byte[] body = serializer.serialize("legacy");
        callback.getValue().handle("consumer", new Delivery(new Envelope(42, false, TOPIC, TOPIC),
                new AMQP.BasicProperties.Builder().messageId("id").headers(headers).build(), body));

        assertThat(received.get().getOriginalQueue()).isEqualTo(TOPIC);
        var retry = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        verify(channel).basicPublish(eq(TOPIC), eq(TOPIC), retry.capture(), eq(body));
        assertThat(retry.getValue().getHeaders())
                .containsEntry("x-delay-original-queue", TOPIC)
                .containsEntry("x-delay-current-retry", 1);
        verify(channel).basicAck(42, false);
    }
}
