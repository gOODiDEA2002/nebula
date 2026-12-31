package io.nebula.messaging.redis.consumer;

import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.annotation.RedisMessageHandler;
import io.nebula.messaging.redis.annotation.RedisMessageHandlerProcessor;
import io.nebula.messaging.redis.config.RedisMessagingProperties;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.Topic;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisConsumerLifecycleTest {
    private final RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
    private final List<MessageListener> bound = new ArrayList<>();
    private final RedisMessagingProperties properties = new RedisMessagingProperties();
    private final RedisMessageSerializer serializer = new RedisMessageSerializer();
    private final RedisMessageConsumer<String> client = new RedisMessageConsumer<>(container, properties, serializer);
    private final List<String> received = new ArrayList<>();

    RedisConsumerLifecycleTest() {
        properties.setChannelPrefix("");
        doAnswer(call -> {
            bound.add(call.getArgument(0));
            return null;
        }).when(container).addMessageListener(any(), any(Topic.class));
        doAnswer(call -> {
            bound.remove(call.<MessageListener>getArgument(0));
            return null;
        }).when(container).removeMessageListener(any(), any(Topic.class));
    }

    private void deliver(MessageListener listener) {
        var json = serializer.serialize(Message.of("q", "value"));
        listener.onMessage(new DefaultMessage("q".getBytes(UTF_8), json.getBytes(UTF_8)), null);
    }

    private MessageHandler<String> handler(String marker) {
        return new MessageHandler<>() {
            public Class<String> getMessageType() { return String.class; }
            public void handle(Message<String> message) { received.add(marker); }
        };
    }

    @Test
    void staleCallbacksCannotCrossRestartReplacementOrCancellation() {
        client.subscribe("q", handler("old"));
        var cancel = client.listen("q", false, String.class, msg -> received.add("scoped"));
        assertThat(bound).isEmpty();
        client.start();
        client.start();
        assertThat(bound).hasSize(2);
        var queued = List.copyOf(bound);
        client.stop();
        client.stop();
        assertThat(bound).isEmpty();
        cancel.run();
        client.subscribe("q", handler("replacement"));
        client.start();
        assertThat(bound).hasSize(1);
        queued.forEach(this::deliver);
        var replaced = bound.getFirst();
        client.subscribe("q", handler("current"));
        deliver(replaced);
        var current = bound.getFirst();
        client.pause();
        deliver(current);
        client.resume();
        deliver(current);
        client.unsubscribe("q");
        deliver(current);
        assertThat(received).containsExactly("current");
        verify(container, never()).stop();
    }

    @Test
    void failedStartRollsBackOnlyItsOwnListenersAndRetriesCleanly() {
        var attempts = new AtomicInteger();
        doAnswer(call -> {
            bound.add(call.getArgument(0));
            if (attempts.incrementAndGet() == 2) throw new IllegalStateException("registration failed");
            return null;
        }).when(container).addMessageListener(any(), any(Topic.class));
        client.subscribe("q", handler("topic"));
        client.subscribePattern("*", handler("pattern"));
        assertThatThrownBy(client::start).hasMessage("registration failed");
        assertThat(client.isRunning()).isFalse();
        assertThat(bound).isEmpty();
        client.start();
        bound.forEach(this::deliver);
        assertThat(received).containsExactlyInAnyOrder("topic", "pattern");
    }

    @Test
    void failedRemovalNeverReactivatesAnOldListener() {
        client.subscribe("q", handler("one"));
        client.start();
        doThrow(new IllegalStateException("offline")).when(container).removeMessageListener(any(), any(Topic.class));
        client.stop();
        client.start();
        assertThat(bound).hasSize(2);
        bound.forEach(this::deliver);
        assertThat(received).containsExactly("one");
    }

    @Test
    void queuedAnnotationRechecksItsOriginalBinding() {
        var tasks = new ArrayList<Runnable>();
        class Orders {
            @RedisMessageHandler(channel = "q", async = true)
            public void receive(String value) { received.add(value); }
        }
        new RedisMessageHandlerProcessor(client, tasks::add).postProcessAfterInitialization(new Orders(), "orders");
        client.start();
        deliver(bound.getFirst());
        client.stop();
        client.start();
        deliver(bound.getFirst());
        assertThat(tasks).hasSize(2);
        tasks.forEach(Runnable::run);
        assertThat(received).containsExactly("value");
    }

    @Test
    void stopDuringDecodePreventsDispatchEvenAfterRestart() throws Exception {
        var decoding = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var slow = new RedisMessageSerializer() {
            @Override public <P> Message<P> deserialize(String json, Class<P> type) {
                if (type == String.class) {
                    decoding.complete(null);
                    release.join();
                }
                return super.deserialize(json, type);
            }
        };
        var reader = new RedisMessageConsumer<String>(container, properties, slow);
        reader.subscribe("q", handler("old"));
        reader.start();
        var task = CompletableFuture.runAsync(() -> deliver(bound.getFirst()));
        try {
            decoding.get(3, TimeUnit.SECONDS);
            reader.stop();
            reader.start();
        } finally {
            release.complete(null);
        }
        task.get(3, TimeUnit.SECONDS);
        assertThat(received).isEmpty();
    }

    @Test
    void handlerCanStopWithoutHoldingTheLifecycleLock() {
        client.listen("q", false, String.class, msg -> {
            assertThat(Thread.holdsLock(client)).isFalse();
            client.stop();
            received.add("finished");
        });
        client.start();
        deliver(bound.getFirst());
        assertThat(received).containsExactly("finished");
        assertThat(client.isRunning()).isFalse();
        assertThat(bound).isEmpty();
    }
}
