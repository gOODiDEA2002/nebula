package io.nebula.messaging.redis.stream;

import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import io.nebula.messaging.redis.producer.RedisMessageProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisPubSubLifecycleTest extends RedisFixture {
    @Test
    void stoppingOneConsumerKeepsTheSharedContainerAndPeerRunning() throws Exception {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.setTaskExecutor(Runnable::run);
        listeners.afterPropertiesSet();
        var first = new RedisMessageConsumer<String>(listeners, properties, serializer);
        var second = new RedisMessageConsumer<String>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<String>(redis, properties, serializer);
        var own = new LinkedBlockingQueue<String>();
        var peer = new LinkedBlockingQueue<String>();
        try {
            first.subscribe(topic, handler(m -> own.add(m.getPayload())));
            second.subscribe(topic, handler(m -> peer.add(m.getPayload())));
            first.start();
            second.start();
            sender.send(topic, "before");
            assertThat(own.poll(4, TimeUnit.SECONDS)).isEqualTo("before");
            assertThat(peer.poll(4, TimeUnit.SECONDS)).isEqualTo("before");
            first.stop();
            assertThat(second.isListening()).isTrue();
            sender.send(topic, "during");
            assertThat(peer.poll(4, TimeUnit.SECONDS)).isEqualTo("during");
            first.start();
            first.start();
            sender.send(topic, "after");
            assertThat(own.poll(4, TimeUnit.SECONDS)).isEqualTo("after");
            assertThat(peer.poll(4, TimeUnit.SECONDS)).isEqualTo("after");
            first.stop();
            sender.send(topic, "marker");
            assertThat(peer.poll(4, TimeUnit.SECONDS)).isEqualTo("marker");
            assertThat(own).isEmpty();
        } finally {
            first.stop();
            second.stop();
            listeners.destroy();
        }
    }

    @Test
    void containerQueueRetainsOriginalRunAcrossRestart() throws Exception {
        var tasks = new LinkedBlockingQueue<Runnable>();
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.setSubscriptionExecutor(executor);
        listeners.setTaskExecutor(tasks::add);
        listeners.afterPropertiesSet();
        var client = new RedisMessageConsumer<String>(listeners, properties, serializer);
        var sender = new RedisMessageProducer<String>(redis, properties, serializer);
        var received = new LinkedBlockingQueue<String>();
        try {
            var cancel = client.listen(topic, false, String.class, m -> received.add(m.getPayload()));
            client.start();
            sender.send(topic, "old");
            var old = tasks.poll(4, TimeUnit.SECONDS);
            assertThat(old).isNotNull();
            client.stop();
            client.start();
            old.run();
            assertThat(received).isEmpty();
            sender.send(topic, "current");
            var current = tasks.poll(4, TimeUnit.SECONDS);
            assertThat(current).isNotNull();
            current.run();
            assertThat(received).containsExactly("current");
            sender.send(topic, "cancelled");
            var cancelled = tasks.poll(4, TimeUnit.SECONDS);
            assertThat(cancelled).isNotNull();
            cancel.run();
            cancelled.run();
            assertThat(received).containsExactly("current");
        } finally {
            client.stop();
            listeners.destroy();
        }
    }
}
