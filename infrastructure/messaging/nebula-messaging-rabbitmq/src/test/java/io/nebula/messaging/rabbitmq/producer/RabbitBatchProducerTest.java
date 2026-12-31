package io.nebula.messaging.rabbitmq.producer;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Return;
import com.rabbitmq.client.ReturnCallback;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.producer.MessageProducer.SendResult;
import io.nebula.messaging.core.serializer.MessageSerializer;
import io.nebula.messaging.rabbitmq.config.RabbitMQProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RabbitBatchProducerTest {
    private final Connection connection = mock(Connection.class);
    private final Channel channel = mock(Channel.class);
    private final MessageSerializer serializer = mock(MessageSerializer.class);
    private RabbitMQMessageProducer<String> producer;

    @BeforeEach
    void open() throws Exception {
        when(connection.createChannel()).thenReturn(channel);
        when(serializer.serialize(any())).thenReturn(new byte[0]);
        var settings = new RabbitMQProperties.Producer();
        settings.setBatchConcurrency(1);
        settings.setBatchQueueCapacity(1);
        producer = new RabbitMQMessageProducer<>(connection, serializer, null, settings);
    }

    @AfterEach
    void close() {
        producer.close();
    }

    @Test
    void rejectsInvalidBatchAndAcceptsEmptyLists() {
        assertThatIllegalArgumentException().isThrownBy(() -> producer.sendBatch(null));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.sendBatch("topic", null));
        assertThatIllegalArgumentException().isThrownBy(() -> producer.sendBatch(" ", List.of()));
        assertThat(producer.sendBatchAsync(null)).isCompletedExceptionally();
        for (var result : List.of(producer.sendBatch(List.of()), producer.sendBatch("t", List.of()),
                producer.sendBatchAsync(List.of()).join())) {
            assertThat(result.isAllSuccess()).isTrue();
            assertThat(result.getTotalCount()).isZero();
            assertThat(result.getResults()).isEmpty();
            assertThat(result.getFailedResults()).isEmpty();
        }
        verifyNoInteractions(connection);
    }

    @Test
    void mixedRoutesAndInvalidItemsPreserveResultPositionsAndStats() throws Exception {
        when(serializer.serialize("bad")).thenThrow(new IllegalArgumentException("invalid body"));
        when(channel.waitForConfirms(5000)).thenReturn(true);
        var result = producer.sendBatch(Arrays.asList(Message.of("t", "broadcast"), null,
                Message.of(" ", "invalid"), Message.of("t", "bad"), Message.of("t", "q", "vip", "queued"),
                Message.of("t", null, "vip", "tagged")));
        assertThat(result.isAllSuccess()).isFalse();
        assertThat(result.getTotalCount()).isEqualTo(6);
        assertThat(result.getSuccessCount()).isEqualTo(3);
        assertThat(result.getFailedCount()).isEqualTo(3);
        assertThat(result.getElapsedTime()).isNotNegative();
        assertThat(result.getResults()).extracting(SendResult::isSuccess)
                .containsExactly(true, false, false, false, true, true);
        assertThat(result.getFailedResults()).containsExactlyElementsOf(result.getResults().subList(1, 4));
        assertThat(result.getFailedResults().getLast().getErrorMessage()).contains("invalid body");
        assertThatThrownBy(() -> result.getResults().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> result.getFailedResults().clear()).isInstanceOf(UnsupportedOperationException.class);
        var order = inOrder(channel);
        order.verify(channel).basicPublish(eq("t"), eq("t"), any(), any());
        order.verify(channel).basicPublish(eq(""), eq("q"), eq(true), any(), any());
        order.verify(channel).basicPublish(eq("t"), eq("vip"), any(), any());
        verify(connection, times(3)).createChannel();
        assertThat(producer.getStats().getSentCount()).isEqualTo(6);
        assertThat(producer.getStats().getFailedCount()).isEqualTo(3);
    }

    @Test
    void sharedTopicKeepsUniqueIdsEvenWithinOneThread() {
        var values = new ArrayList<>(IntStream.range(0, 1000).mapToObj(Integer::toString).toList());
        values.add(500, null);
        var results = producer.sendBatch("topic", values);
        assertThat(results.getSuccessCount()).isEqualTo(1000);
        assertThat(results.getFailedResults()).containsExactly(results.getResults().get(500));
        var ids = new ArrayList<>(results.getResults().stream().map(SendResult::getMessageId).toList());
        ids.add(producer.send("topic", "single").getMessageId());
        assertThat(ids).allMatch(id -> id.startsWith("MSG_")).doesNotHaveDuplicates();
    }

    @Test
    void failedReturnTimeoutNackOrDisconnectNeverReplaysEarlierMessages() throws Exception {
        var listener = ArgumentCaptor.forClass(ReturnCallback.class);
        when(channel.addReturnListener(listener.capture())).thenReturn(null);
        when(channel.waitForConfirms(5000)).thenReturn(true).thenAnswer(call -> {
            listener.getValue().handle(new Return(312, "NO_ROUTE", "", "q", null, new byte[0]));
            return true;
        }).thenThrow(new TimeoutException()).thenReturn(false).thenThrow(new IllegalStateException("disconnected"))
                .thenReturn(true);
        doThrow(new IOException("close failure")).doNothing().when(channel).close();
        var result = producer.sendBatch(IntStream.range(0, 6)
                .mapToObj(i -> Message.of("t", "q", Integer.toString(i))).toList());
        assertThat(result.getResults()).extracting(SendResult::isSuccess)
                .containsExactly(true, false, false, false, false, true);
        assertThat(result.getResults().get(1).getErrorMessage()).contains("NO_ROUTE");
        assertThat(result.getResults().get(2).getErrorMessage()).contains("未知");
        assertThat(result.getResults().get(3).getErrorMessage()).contains("拒绝");
        assertThat(result.getResults().get(4).getErrorMessage()).contains("disconnected");
        verify(channel, times(6)).basicPublish(eq(""), eq("q"), eq(true), any(), any());
        verify(channel).abort();
        assertThat(producer.getStats().getSentCount()).isEqualTo(6);
        assertThat(producer.getStats().getSuccessCount()).isEqualTo(2);
    }

    @Test
    void interruptStopsRemainingItemsAndPreservesInterruptStatus() throws Exception {
        when(channel.waitForConfirms(5000)).thenThrow(new InterruptedException("interrupted"));
        try {
            var result = producer.sendBatch(List.of(Message.of("t", "ok"), Message.of("t", "q", "interrupt"),
                    Message.of("t", "skipped")));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(result.getResults().get(1).getException()).isInstanceOf(InterruptedException.class);
            assertThat(result.getResults().getLast().getErrorMessage()).contains("未发送");
            verify(serializer, never()).serialize("skipped");
            verify(connection, times(2)).createChannel();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void boundedAsyncBatchesSnapshotHeadersMessageAndInputOrderBeforeEnqueue() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        when(serializer.serialize("block")).thenAnswer(call -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new byte[0];
        });
        var active = producer.sendBatchAsync(List.of(Message.of("t", "block")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var message = Message.of("topic", null, "tag", "original");
        message.getHeaders().put("trace", "before");
        var input = new ArrayList<>(List.of(message, Message.of("other", "next")));
        var queued = producer.sendBatchAsync(input);
        try {
            message.setTag("changed");
            message.setPayload("changed");
            message.getHeaders().put("trace", "after");
            input.clear();
            assertThat(producer.sendBatchAsync(List.of(Message.of("t", "excess"))))
                    .failsWithin(1, TimeUnit.SECONDS).withThrowableOfType(java.util.concurrent.ExecutionException.class)
                    .withCauseInstanceOf(RejectedExecutionException.class);
        } finally {
            release.countDown();
        }
        assertThat(active.get(5, TimeUnit.SECONDS).isAllSuccess()).isTrue();
        assertThat(queued.get(5, TimeUnit.SECONDS).getResults()).extracting(SendResult::getTopic)
                .containsExactly("topic", "other");
        verify(channel).basicPublish(eq("topic"), eq("tag"),
                argThat(props -> props.getHeaders().get("trace").equals("before")), any());
        verify(serializer).serialize("original");
        verify(serializer, never()).serialize("excess");
    }

    @Test
    void stopCompletesQueuedFutureAndSuppressesUnsentItems() throws Exception {
        var entered = new CountDownLatch(1);
        when(channel.waitForConfirms(5000)).thenAnswer(call -> {
            entered.countDown();
            return new CountDownLatch(1).await(5, TimeUnit.SECONDS);
        });
        var active = producer.sendBatchAsync(List.of(Message.of("t", "q", "block"), Message.of("t", "next")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var queued = producer.sendBatchAsync(List.of(Message.of("t", "queued")));
        producer.stop();
        assertThat(queued).isCompletedExceptionally();
        assertThat(active.get(5, TimeUnit.SECONDS).getResults().getLast().getErrorMessage()).contains("未发送");
        assertThat(producer.sendBatchAsync(List.of(Message.of("t", "stopped")))).isCompletedExceptionally();
        verify(connection).createChannel();
        producer.start();
        assertThat(producer.sendBatchAsync(List.of(Message.of("t", "after"))).join().isAllSuccess()).isTrue();
    }
}
