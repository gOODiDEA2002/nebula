package io.nebula.messaging.rabbitmq.producer;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.producer.MessageProducer;
import io.nebula.messaging.core.serializer.MessageSerializer;
import io.nebula.messaging.rabbitmq.delay.DelayMessageProducer;
import io.nebula.messaging.rabbitmq.config.RabbitMQProperties;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ReturnCallback;
import com.rabbitmq.client.Return;
import java.util.concurrent.TimeoutException;
import com.rabbitmq.client.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * RabbitMQMessageProducer单元测试
 */
@ExtendWith(MockitoExtension.class)
class RabbitMQMessageProducerTest {
    
    @Mock
    private Connection connection;
    
    @Mock
    private Channel channel;
    
    @Mock
    private MessageSerializer messageSerializer;
    
    @Mock
    private DelayMessageProducer delayMessageProducer;
    
    private RabbitMQMessageProducer<String> producer;
    
    @BeforeEach
    void setUp() throws Exception {
        lenient().when(connection.createChannel()).thenReturn(channel);
        lenient().when(messageSerializer.serialize(any())).thenReturn("test-message".getBytes());
        
        producer = new RabbitMQMessageProducer<>(connection, messageSerializer, delayMessageProducer);
    }
    
    @Test
    void testSendWithTopicAndPayload() throws Exception {
        String topic = "test.topic";
        String payload = "test message";
        
        MessageProducer.SendResult result = producer.send(topic, payload);
        
        assertThat(result).isNotNull();
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTopic()).isEqualTo(topic);
        verify(messageSerializer).serialize(payload);
        verify(channel).basicPublish(eq(topic), anyString(), any(), any(byte[].class));
    }
    
    @Test
    void testSendWithMessage() throws Exception {
        String topic = "test.topic";
        String payload = "test payload";
        Message<String> message = Message.<String>builder()
                .topic(topic)
                .payload(payload)
                .build();
        
        MessageProducer.SendResult result = producer.send(message);
        
        assertThat(result).isNotNull();
        assertThat(result.isSuccess()).isTrue();
        verify(channel).basicPublish(eq(topic), anyString(), any(), any(byte[].class));
    }
    
    @Test
    void testSendWithTagRoutesByTag() throws Exception {
        // T-C1-6: 带 tag 的消息路由键必须是 tag, 匹配 subscribeWithTag 的 queueBind(queue, topic, tag)
        Message<String> message = Message.<String>builder()
                .topic("test.topic")
                .tag("vip")
                .payload("tagged payload")
                .build();
        
        MessageProducer.SendResult result = producer.send(message);
        
        assertThat(result.isSuccess()).isTrue();
        verify(channel).basicPublish(eq("test.topic"), eq("vip"), any(), any(byte[].class));
    }
    
    @Test
    void testSendWithoutTagRoutesByTopic() throws Exception {
        Message<String> message = Message.<String>builder()
                .topic("test.topic")
                .payload("plain payload")
                .build();
        
        producer.send(message);
        
        // 无 tag: 路由键=topic, 匹配 subscribe 的 queueBind(queue, topic, topic)
        verify(channel).basicPublish(eq("test.topic"), eq("test.topic"), any(), any(byte[].class));
    }
    
    @Test
    void testSendWithTopicQueueAndPayload() throws Exception {
        String topic = "test.topic";
        String queue = "test.queue";
        String payload = "test message";
        
        when(channel.waitForConfirms(5000L)).thenReturn(true);
        MessageProducer.SendResult result = producer.send(topic, queue, payload);
        
        assertThat(result).isNotNull();
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTopic()).isEqualTo(topic);
        assertThat(result.getQueue()).isEqualTo(queue);
        verify(channel).queueDeclare(eq(queue), anyBoolean(), anyBoolean(), anyBoolean(), any());
        verify(channel, never()).queueBind(anyString(), anyString(), anyString());
        verify(channel).confirmSelect();
        verify(channel).basicPublish(eq(""), eq(queue), eq(true), any(), any(byte[].class));
    }

    @Test
    void unsupportedTransactionsNeverStartLocalWorkOrPublish() throws Exception {
        for (var state : MessageProducer.TransactionResult.values()) {
            assertThatThrownBy(() -> producer.sendTransactionMessage("t", "v", message -> {
                fail("不应执行事务回调");
                return state;
            })).isInstanceOf(UnsupportedOperationException.class);
        }
        assertThatThrownBy(() -> producer.sendTransactionMessage("t", "v", message -> {
            throw new IllegalStateException();
        })).isInstanceOf(UnsupportedOperationException.class);
        verify(connection, never()).createChannel();
        assertThat(producer.getStats().getSentCount()).isZero();
        assertThat(producer.getStats().getSuccessCount()).isZero();
        assertThat(producer.send("t", "v").isSuccess()).isTrue();
    }

    @Test
    void taggedQueueUsesDefaultExchangeAndRetainsHeaders() throws Exception {
        when(channel.waitForConfirms(5000L)).thenReturn(true);
        var message = Message.<String>builder().topic("topic").queue("q").tag("vip")
                .headers(Map.of("trace", "abc")).payload("v").build();
        assertThat(producer.sendAsync(message).join().isSuccess()).isTrue();
        verify(channel).basicPublish(eq(""), eq("q"), eq(true), argThat(properties ->
                properties.getHeaders().get("trace").equals("abc")
                        && properties.getHeaders().get("x-nebula-tag").equals("vip")), any());
        assertThat(message.getHeaders()).containsOnly(entry("trace", "abc"));
    }

    @Test
    void orderedShardDoesNotBecomeQueue() throws Exception {
        when(channel.waitForConfirms(5000L)).thenReturn(true);
        assertThat(producer.sendOrderedMessage("t", "v", "shard").isSuccess()).isTrue();
        verify(channel, never()).queueDeclare(anyString(), anyBoolean(), anyBoolean(), anyBoolean(), any());
        verify(channel).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
    }

    @Test
    void publisherSettingsControlDirectSend() throws Exception {
        var settings = new RabbitMQProperties.Producer();
        settings.setPublisherConfirms(false);
        settings.setPublisherReturns(false);
        var client = new RabbitMQMessageProducer<String>(connection, messageSerializer, null, settings);
        assertThat(client.send("t", "q", "v").isSuccess()).isTrue();
        verify(channel, never()).confirmSelect();
        verify(channel, never()).waitForConfirms(anyLong());
        verify(channel).basicPublish(eq(""), eq("q"), eq(false), any(), any());
    }

    @Test
    void negativeConfirmAndTimeoutAreNotRetried() throws Exception {
        when(channel.waitForConfirms(5000L)).thenReturn(false).thenThrow(new TimeoutException());
        assertThat(producer.send("t", "q", "v").isSuccess()).isFalse();
        var result = producer.send("t", "q", "v");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("未知");
        verify(channel, times(2)).basicPublish(eq(""), eq("q"), eq(true), any(), any());
    }

    @Test
    void returnedPublishFailsEvenWithPositiveConfirm() throws Exception {
        var listener = org.mockito.ArgumentCaptor.forClass(ReturnCallback.class);
        when(channel.addReturnListener(listener.capture())).thenReturn(null);
        when(channel.waitForConfirms(5000L)).thenAnswer(call -> {
            listener.getValue().handle(new Return(312, "NO_ROUTE", "", "q", null, new byte[0]));
            return true;
        });
        var result = producer.send("t", "q", "v");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("NO_ROUTE");
    }
    
    @Test
    void testSendWithHeaders() throws Exception {
        String topic = "test.topic";
        String payload = "test message";
        Map<String, String> headers = new HashMap<>();
        headers.put("key1", "value1");
        headers.put("key2", "value2");
        
        MessageProducer.SendResult result = producer.send(topic, payload, headers);
        
        assertThat(result).isNotNull();
        assertThat(result.isSuccess()).isTrue();
        verify(channel).basicPublish(eq(topic), anyString(), any(), any(byte[].class));
    }
    
    @Test
    void testSendException() throws Exception {
        String topic = "test.topic";
        String payload = "test message";
        
        doThrow(new IOException("Connection error")).when(channel).basicPublish(anyString(), anyString(), any(), any(byte[].class));
        
        MessageProducer.SendResult result = producer.send(topic, payload);
        
        assertThat(result).isNotNull();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("Connection error");
    }

    @Test
    void testProducerStatsTrackSuccessFailureAndReset() throws Exception {
        producer.send("test.topic", "success");
        doThrow(new IOException("Connection error")).when(channel)
                .basicPublish(anyString(), anyString(), any(), any(byte[].class));
        producer.send("test.topic", "failure");

        MessageProducer.ProducerStats stats = producer.getStats();
        assertThat(stats.getSentCount()).isEqualTo(2);
        assertThat(stats.getSuccessCount()).isEqualTo(1);
        assertThat(stats.getFailedCount()).isEqualTo(1);
        assertThat(stats.getSuccessRate()).isEqualTo(0.5);
        assertThat(stats.getStartTime()).isPositive();

        stats.reset();
        assertThat(producer.getStats().getSentCount()).isZero();
    }
    
    @Test
    void testStart() {
        assertThatCode(() -> producer.start()).doesNotThrowAnyException();
    }
    
    @Test
    void testStop() {
        assertThatCode(() -> producer.stop()).doesNotThrowAnyException();
    }
    
    @Test
    void testIsAvailable() throws Exception {
        when(connection.isOpen()).thenReturn(true);
        producer.start(); // isAvailable需要started标志为true
        assertThat(producer.isAvailable()).isTrue();
    }
}
