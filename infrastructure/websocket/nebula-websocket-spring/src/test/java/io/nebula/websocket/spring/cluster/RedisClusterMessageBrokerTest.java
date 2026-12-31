package io.nebula.websocket.spring.cluster;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.RedisMessageManager;
import io.nebula.messaging.redis.config.RedisMessagingProperties;
import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import io.nebula.messaging.redis.producer.RedisMessageProducer;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import io.nebula.websocket.core.cluster.ClusterMessageBroker;
import io.nebula.websocket.core.message.WebSocketMessage;
import io.nebula.websocket.core.session.DefaultSessionRegistry;
import io.nebula.websocket.core.session.SessionRegistry;
import io.nebula.websocket.core.session.WebSocketSession;
import io.nebula.websocket.spring.SpringWebSocketMessageService;
import io.nebula.websocket.spring.config.WebSocketAutoConfiguration;
import io.nebula.websocket.spring.config.WebSocketProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.Topic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RedisClusterMessageBrokerTest {
    private final RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
    private final RedisMessagingProperties redis = new RedisMessagingProperties();
    private final RedisMessageSerializer serializer = new RedisMessageSerializer();
    private final SessionRegistry sessions = new DefaultSessionRegistry();
    private final StringRedisTemplate template = mock(StringRedisTemplate.class);
    private final RedisMessageProducer<Object> producer = spy(new RedisMessageProducer<>(template, redis, serializer));
    private final RedisMessageConsumer<Object> consumer = new RedisMessageConsumer<>(container, redis, serializer);
    private final RedisMessageManager manager = new RedisMessageManager(redis, serializer, producer, consumer);
    private final Map<MessageListener, String> listeners = new LinkedHashMap<>();

    private ApplicationContextRunner context() {
        redis.setChannelPrefix("app:");
        doReturn(true).when(producer).isAvailable();
        when(container.isListening()).thenReturn(true);
        doAnswer(call -> {
            listeners.put(call.getArgument(0), call.<Topic>getArgument(1).getTopic());
            return null;
        }).when(container).addMessageListener(any(), any(Topic.class));
        doAnswer(call -> {
            listeners.remove(call.<MessageListener>getArgument(0));
            return null;
        }).when(container).removeMessageListener(any(), any(Topic.class));
        return new ApplicationContextRunner()
                .withUserConfiguration(WebSocketAutoConfiguration.RedisClusterAutoConfiguration.class)
                .withBean(SessionRegistry.class, () -> sessions)
                .withBean(WebSocketProperties.class, () -> {
                    var properties = new WebSocketProperties();
                    properties.getCluster().setChannelPrefix("ws:");
                    return properties;
                })
                .withPropertyValues("nebula.websocket.cluster.enabled=true");
    }

    private ApplicationContextRunner withRedis() {
        return context().withBean("redisMessageManager", RedisMessageManager.class, () -> manager);
    }

    @Test
    void manualFactoryRetainsTheTwoArgumentEntryPoint() {
        redis.setChannelPrefix("app:");
        var properties = new WebSocketProperties();
        properties.getCluster().setChannelPrefix("ws:");
        var factory = new WebSocketAutoConfiguration.RedisClusterAutoConfiguration();
        var broker = factory.redisClusterMessageBroker((Object) manager, properties);
        broker.start();
        try {
            broker.publishToUser("u:1", WebSocketMessage.of("event", "manual"));
            verify(template).convertAndSend(eq("app:ws:user:u:1"), any());
            assertThat(listeners).isEmpty();
        } finally {
            broker.stop();
        }
    }

    @Test
    void scopedSubscriptionsStartOnceAndDoNotRemoveUserListeners() {
        withRedis().run(ctx -> {
            var broker = ctx.getBean(ClusterMessageBroker.class);
            assertThat(ctx.getBean("redisClusterMessageBroker")).isSameAs(broker);
            broker.start();
            assertThat(broker.isAvailable()).isTrue();
            assertThat(listeners.values()).containsExactlyInAnyOrder(
                    "app:ws:user:*", "app:ws:broadcast", "app:ws:topic:*");
            manager.subscribe("ws:broadcast", msg -> {});
            var external = new ArrayList<>(listeners.keySet()).getLast();
            broker.stop();
            broker.stop();
            assertThat(broker.isAvailable()).isFalse();
            assertThat(listeners).containsOnlyKeys(external);
            broker.start();
            assertThat(listeners).hasSize(4);
        });
        // 上下文关闭后管理器停止，业务订阅也应解除绑定。
        assertThat(listeners).isEmpty();
    }

    @Test
    void unavailableWhileListenerIsOfflineAndRecoversWhenResubscribed() {
        withRedis().run(ctx -> {
            var broker = ctx.getBean(ClusterMessageBroker.class);
            when(container.isListening()).thenReturn(false, true);
            assertThat(broker.isAvailable()).isFalse();
            assertThat(broker.isAvailable()).isTrue();
        });
    }

    @Test
    void failedStartReleasesPartiallyInstalledListeners() {
        var runner = withRedis();
        var registrations = new AtomicInteger();
        doAnswer(call -> {
            listeners.put(call.getArgument(0), call.<Topic>getArgument(1).getTopic());
            if (registrations.incrementAndGet() == 2) {
                throw new IllegalStateException("subscription failed");
            }
            return null;
        }).when(container).addMessageListener(any(), any(Topic.class));
        runner.run(ctx -> assertThat(ctx).hasFailed()
                .getFailure().hasRootCauseMessage("subscription failed"));
        assertThat(listeners).isEmpty();
    }

    @Test
    void senderSkipsOwnEchoAndDoesNotLeakMetadata() {
        var session = session("one", "u:1");
        withRedis().run(ctx -> {
            var broker = ctx.getBean(ClusterMessageBroker.class);
            var service = new SpringWebSocketMessageService(sessions, broker);
            var message = WebSocketMessage.of("event", "payload");
            message.getHeaders().put("trace", "123");
            doAnswer(call -> {
                String json = call.getArgument(1);
                assertThat(serializer.deserialize(json).getHeaders()).isNotEmpty();
                deliver("app:ws:user:*", "app:ws:user:u:1", json);
                return 1L;
            }).when(template).convertAndSend(eq("app:ws:user:u:1"), any());
            assertThat(service.sendToUser("u:1", message)).isOne();
            verify(template).convertAndSend(eq("app:ws:user:u:1"), any());
            verify(session, times(1)).send(any());
            assertThat(message.getHeaders()).containsOnly(Map.entry("trace", "123"));
        });
    }

    @Test
    void failedPublishPreservesLocalCountAndExplicitSubscriptionsAreIndependent() {
        var session = session("one", "u:1");
        withRedis().run(ctx -> {
            var broker = ctx.getBean(ClusterMessageBroker.class);
            var service = new SpringWebSocketMessageService(sessions, broker);
            doThrow(new IllegalStateException("offline")).when(template)
                    .convertAndSend(eq("app:ws:broadcast"), any());
            var message = WebSocketMessage.of("event", "payload");
            assertThat(service.broadcast(message)).isOne();
            assertThat(producer.getStats().getFailedCount()).isOne();
            verify(session).send(message);

            var received = new ArrayList<WebSocketMessage<String>>();
            broker.<String>subscribe("custom", received::add);
            deliver("app:ws:custom", "app:ws:custom", serializer.serialize(Message.of("ws:custom", message)));
            assertThat(received).containsExactly(message);
            broker.unsubscribe("custom");
            assertThat(listeners).hasSize(3);
        });
    }

    @Test
    void remoteDeliveryKeepsColonsAndSurvivesBrokenPayloadAndConnection() {
        var failed = session("broken", "u:1");
        doThrow(new IllegalStateException("closed")).when(failed).send(any());
        var user = session("one", "u:1");
        var other = session("two", "other");
        when(other.getAttribute("subscribed_topics")).thenReturn(List.of("t:2"));
        var message = WebSocketMessage.of("event", "payload");
        withRedis().run(ctx -> {
            assertThat(ctx).hasNotFailed();
            deliver("app:ws:user:*", "app:ws:user:u:1", "broken json");
            deliver("app:ws:user:*", "app:ws:user:u:1",
                    serializer.serialize(Message.of("ws:broadcast", message)));
            assertThat(consumer.getStats().getFailedCount()).isEqualTo(2);
            deliver("app:ws:user:*", "app:ws:user:u:1",
                    serializer.serialize(Message.of("ws:user:u:1", message)));
            verify(user).send(message);
            verify(other, never()).send(any());
            deliver("app:ws:topic:*", "app:ws:topic:t:2",
                    serializer.serialize(Message.of("ws:topic:t:2", message)));
            verify(other).send(message);
            deliver("app:ws:broadcast", "app:ws:broadcast",
                    serializer.serialize(Message.of("ws:broadcast", message)));
            verify(user, times(2)).send(message);
            verify(other, times(2)).send(message);
            verify(template, never()).convertAndSend(anyString(), any());
        });
    }

    @Test
    void queueSuffixCannotRedirectMessageToShorterUserId() {
        var shorter = session("one", "u");
        var intended = session("two", "u:1");
        var message = WebSocketMessage.of("event", "payload");
        withRedis().run(ctx -> {
            deliver("app:ws:user:*", "app:ws:user:u:1",
                    serializer.serialize(Message.of("ws:user:u", "1", message)));
            verify(shorter, never()).send(any());
            verify(intended, never()).send(any());
            assertThat(consumer.getStats().getFailedCount()).isOne();
        });
    }

    @Test
    void builtInClusterRequiresRedisButCustomBrokerDoesNot() {
        context().run(ctx -> assertThat(ctx).hasFailed());
        context().withBean(ClusterMessageBroker.class, () -> mock(ClusterMessageBroker.class))
                .run(ctx -> assertThat(ctx).hasSingleBean(ClusterMessageBroker.class));
    }

    private WebSocketSession session(String id, String userId) {
        var session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.getUserId()).thenReturn(userId);
        sessions.register(session);
        return session;
    }

    private void deliver(String pattern, String channel, String body) {
        var listener = listeners.entrySet().stream().filter(entry -> entry.getValue().equals(pattern))
                .findFirst().orElseThrow().getKey();
        listener.onMessage(new DefaultMessage(channel.getBytes(UTF_8), body.getBytes(UTF_8)), null);
    }
}
