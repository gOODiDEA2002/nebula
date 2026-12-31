package io.nebula.messaging.rabbitmq.producer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Return;
import com.rabbitmq.client.ReturnCallback;
import com.rabbitmq.client.ShutdownListener;
import io.nebula.messaging.core.serializer.MessageSerializer;
import io.nebula.messaging.rabbitmq.config.RabbitMQProperties;
import io.nebula.messaging.rabbitmq.consumer.RabbitMQMessageConsumer;
import io.nebula.messaging.rabbitmq.manager.RabbitMQMessageManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RabbitOrderedProducerTest {
    private final Connection connection = mock(Connection.class);
    private final MessageSerializer serializer = mock(MessageSerializer.class);
    private final RabbitMQProperties.Producer settings = new RabbitMQProperties.Producer();
    private RabbitMQMessageProducer<String> producer;

    private void open(Channel... channels) throws Exception {
        var creation = when(connection.createChannel());
        for (var channel : channels) {
            creation = creation.thenReturn(channel);
            when(channel.isOpen()).thenReturn(true);
            when(channel.waitForConfirms(123)).thenReturn(true);
        }
        when(serializer.serialize(any())).thenReturn(new byte[0]);
        settings.setPublisherConfirms(false);
        settings.setPublisherReturns(false);
        settings.setConfirmTimeout(123);
        producer = new RabbitMQMessageProducer<>(connection, serializer, null, settings);
    }

    @AfterEach
    void close() {
        if (producer != null) {
            producer.close();
        }
    }

    @Test
    void rejectsEmptyKeyAndInvalidLimits() throws Exception {
        assertThat(settings.getOrderedChannels()).isEqualTo(16);
        assertThat(settings.getBatchConcurrency()).isEqualTo(4);
        assertThat(settings.getBatchQueueCapacity()).isEqualTo(16);
        assertThatIllegalArgumentException().isThrownBy(() -> settings.setBatchConcurrency(0));
        assertThatIllegalArgumentException().isThrownBy(() -> settings.setOrderedChannels(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> settings.setBatchQueueCapacity(0));
        open(mock(Channel.class));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.sendOrderedMessage("t", "v", " "));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.sendOrderedMessage("t", "q", "v", null));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.sendOrderedMessage(" ", "v", "key"));
        settings.setConfirmTimeout(0);
        assertThat(producer.sendOrderedMessage("t", "v", "key").isSuccess()).isFalse();
        verify(connection, never()).createChannel();
    }

    @Test
    void directSendsIgnoreTopicForPartitioningAndAlwaysConfirm() throws Exception {
        Channel first = mock(Channel.class);
        Channel second = mock(Channel.class);
        settings.setOrderedChannels(2);
        open(first, second);
        for (int i = 0; i < 100; i++) {
            assertThat(producer.sendOrderedMessage("topic" + i, "q", "body", "key").isSuccess()).isTrue();
        }
        verify(connection).createChannel();
        verify(first).confirmSelect();
        verify(first).addReturnListener(any(ReturnCallback.class));
        verify(first, times(100)).basicPublish(eq(""), eq("q"), eq(true), any(), any());
        verify(first, times(100)).waitForConfirms(123);
        for (int i = 0; i < 100; i++) {
            assertThat(producer.sendOrderedMessage("topic", "q", "body", "key" + i).isSuccess()).isTrue();
        }
        verify(connection, times(2)).createChannel();
        producer.close();
        producer.stop();
        verify(first).close();
        verify(second).close();
        verify(connection, never()).close();
    }

    @Test
    void pausedPublishBlocksOnlyItsOwnLane() throws Exception {
        Channel first = mock(Channel.class);
        Channel second = mock(Channel.class);
        settings.setOrderedChannels(2);
        open(first, second);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(first).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var active = tasks.submit(() -> producer.sendOrderedMessage("t", "first", "a"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var next = tasks.submit(() -> {
                waiting.countDown();
                return producer.sendOrderedMessage("t", "second", "a");
            });
            try {
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                var parallel = tasks.submit(() -> producer.sendOrderedMessage("t", "other", "b"));
                assertThat(parallel.get(2, TimeUnit.SECONDS).isSuccess()).isTrue();
                assertThatThrownBy(() -> next.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                verify(first, times(1)).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
                verify(second).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
            } finally {
                release.countDown();
            }
            assertThat(active.get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(next.get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        var order = inOrder(first);
        order.verify(first).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
        order.verify(first).waitForConfirms(123);
        order.verify(first).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
        order.verify(first).waitForConfirms(123);
    }

    @Test
    void staleReturnAndTimedOutConfirmationNeverAffectNextPublish() throws Exception {
        Channel first = mock(Channel.class);
        Channel second = mock(Channel.class);
        open(first, second);
        var oldListener = ArgumentCaptor.forClass(ReturnCallback.class);
        var newListener = ArgumentCaptor.forClass(ReturnCallback.class);
        var oldProps = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        var newProps = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        when(first.addReturnListener(oldListener.capture())).thenReturn(null);
        when(second.addReturnListener(newListener.capture())).thenReturn(null);
        doNothing().when(first).basicPublish(eq("t"), eq("t"), eq(true), oldProps.capture(), any());
        doNothing().when(second).basicPublish(eq("t"), eq("t"), eq(true), newProps.capture(), any());
        when(first.waitForConfirms(123)).thenThrow(new TimeoutException()).thenReturn(true);
        when(second.waitForConfirms(123)).thenAnswer(call -> {
            oldListener.getValue().handle(rejection(newProps.getValue()));
            newListener.getValue().handle(rejection(oldProps.getValue()));
            return true;
        }).thenAnswer(call -> {
            newListener.getValue().handle(rejection(newProps.getValue()));
            return true;
        });
        assertThat(producer.sendOrderedMessage("t", "timeout", "k").getErrorMessage()).contains("未知");
        verify(first).close();
        assertThat(producer.sendOrderedMessage("t", "confirmed", "k").isSuccess()).isTrue();
        assertThat(producer.sendOrderedMessage("t", "returned", "k").getErrorMessage()).contains("NO_ROUTE");
        verify(first).waitForConfirms(123);
        verify(second, times(2)).waitForConfirms(123);
        verify(connection, times(2)).createChannel();
        assertThat(producer.getStats().getSentCount()).isEqualTo(3);
    }

    private Return rejection(AMQP.BasicProperties properties) {
        return new Return(312, "NO_ROUTE", "t", "t", properties, new byte[0]);
    }

    @Test
    void recoveredChannelCannotReportSuccessFromAnotherSession() throws Exception {
        Channel first = mock(Channel.class);
        Channel second = mock(Channel.class);
        open(first, second);
        var shutdown = ArgumentCaptor.forClass(ShutdownListener.class);
        doNothing().when(first).addShutdownListener(shutdown.capture());
        when(first.waitForConfirms(123)).thenAnswer(call -> {
            shutdown.getValue().shutdownCompleted(null);
            return true;
        });
        assertThat(producer.sendOrderedMessage("t", "lost", "k").getErrorMessage()).contains("未知");
        assertThat(producer.sendOrderedMessage("t", "ok", "k").isSuccess()).isTrue();
        verify(first).close();
        verify(second).waitForConfirms(123);
    }

    @Test
    void stopWaitsForActiveConfirmationAndRejectsWaitingPublishers() throws Exception {
        var channel = mock(Channel.class);
        open(channel);
        when(connection.isOpen()).thenReturn(true);
        producer.start();
        var confirming = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(channel.waitForConfirms(123)).thenAnswer(call -> {
            confirming.countDown();
            return release.await(5, TimeUnit.SECONDS);
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var active = workers.submit(() -> producer.sendOrderedMessage("t", "active", "k"));
            assertThat(confirming.await(5, TimeUnit.SECONDS)).isTrue();
            var waiting = workers.submit(() -> producer.sendOrderedMessage("t", "waiting", "k"));
            var stopping = workers.submit(producer::stop);
            try {
                org.awaitility.Awaitility.await().atMost(2, TimeUnit.SECONDS).until(() -> !producer.isAvailable());
                assertThat(stopping.isDone()).isFalse();
                verify(channel, never()).close();
            } finally {
                release.countDown();
            }
            stopping.get(5, TimeUnit.SECONDS);
            assertThat(active.get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(waiting.get(5, TimeUnit.SECONDS).isSuccess()).isFalse();
        }
        verify(channel).close();
        verify(channel).basicPublish(eq("t"), eq("t"), eq(true), any(), any());
    }

    @Test
    void initializationFailureAndManagerRestartReleaseChannels() throws Exception {
        Channel failed = mock(Channel.class);
        Channel active = mock(Channel.class);
        Channel restarted = mock(Channel.class);
        open(failed, active, restarted);
        when(failed.confirmSelect()).thenThrow(new IOException("confirm setup failed"));
        var manager = new RabbitMQMessageManager(producer, mock(RabbitMQMessageConsumer.class), null);
        manager.start();
        assertThat(producer.sendOrderedMessage("t", "failed", "k").isSuccess()).isFalse();
        verify(failed).close();
        assertThat(producer.sendOrderedMessage("t", "ok", "k").isSuccess()).isTrue();
        manager.stop();
        verify(active).close();
        assertThat(producer.sendOrderedMessage("t", "stopped", "k").isSuccess()).isFalse();
        verify(connection, times(2)).createChannel();
        manager.start();
        assertThat(producer.sendOrderedMessage("t", "restarted", "k").isSuccess()).isTrue();
        verify(restarted).waitForConfirms(123);
        manager.stop();
        verify(restarted).close();
    }
}
