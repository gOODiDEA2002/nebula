package io.nebula.websocket.spring.cluster;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.RedisMessageManager;
import io.nebula.websocket.core.cluster.ClusterMessageBroker;
import io.nebula.websocket.core.message.WebSocketMessage;
import io.nebula.websocket.core.session.SessionRegistry;
import io.nebula.websocket.spring.SpringWebSocketMessageService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 基于 Redis Pub/Sub 的 WebSocket 集群消息代理。
 */
@Slf4j
public class RedisClusterMessageBroker implements ClusterMessageBroker {
    private static final String USER = "user:";
    private static final String BROADCAST = "broadcast";
    private static final String TOPIC = "topic:";
    private static final String NODE_HEADER = "nebula-websocket-origin";

    private final RedisMessageManager redisMessageManager;
    private final String channelPrefix;
    private final String nodeId = UUID.randomUUID().toString();
    private final SpringWebSocketMessageService localDelivery;
    private final List<Runnable> clusterListeners = new ArrayList<>();
    private final Map<String, List<Runnable>> subscriptions = new HashMap<>();
    private volatile boolean running;

    /** 保留仅使用显式频道订阅的构造入口。 */
    public RedisClusterMessageBroker(RedisMessageManager redisMessageManager, String channelPrefix) {
        this(redisMessageManager, channelPrefix, null);
    }

    public RedisClusterMessageBroker(RedisMessageManager redisMessageManager, String channelPrefix,
                                     SessionRegistry sessionRegistry) {
        this.redisMessageManager = redisMessageManager;
        this.channelPrefix = channelPrefix;
        // 远端消息只投递本机会话，不再发布回 Redis。
        this.localDelivery = sessionRegistry == null ? null : new SpringWebSocketMessageService(sessionRegistry, null);
    }

    @PostConstruct
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (localDelivery != null) {
            try {
                listen(USER + "*", true);
                listen(BROADCAST, false);
                listen(TOPIC + "*", true);
            } catch (RuntimeException failure) {
                cancel(clusterListeners);
                throw failure;
            }
        }
        running = true;
        log.info("Redis 集群消息代理已启动, channelPrefix={}", channelPrefix);
    }

    private void listen(String channel, boolean pattern) {
        clusterListeners.add(redisMessageManager.getPubsubConsumer()
                .listen(channelPrefix + channel, pattern, WebSocketMessage.class, this::receive));
    }

    @SuppressWarnings("rawtypes")
    private void receive(Message<WebSocketMessage> envelope) {
        if (!running || nodeId.equals(envelope.getHeaders().get(NODE_HEADER))) {
            return;
        }
        // WebSocket 的完整目标位于 topic，队列后缀不能拆成另一个用户或主题。
        if (envelope.getQueue() != null && !envelope.getQueue().isBlank()) {
            throw new IllegalArgumentException("WebSocket 集群消息不能带队列后缀");
        }
        String channel = envelope.getTopic();
        WebSocketMessage<?> message = envelope.getPayload();
        if (message == null || channel == null || !channel.startsWith(channelPrefix)) {
            throw new IllegalArgumentException("无效的 WebSocket 集群消息");
        }
        String target = channel.substring(channelPrefix.length());
        if (target.equals(BROADCAST)) {
            localDelivery.broadcast(message);
        } else if (target.startsWith(USER) && target.length() > USER.length()) {
            localDelivery.sendToUser(target.substring(USER.length()), message);
        } else if (target.startsWith(TOPIC) && target.length() > TOPIC.length()) {
            localDelivery.sendToTopic(target.substring(TOPIC.length()), message);
        } else {
            throw new IllegalArgumentException("无效的 WebSocket 集群频道: " + channel);
        }
    }

    @PreDestroy
    @Override
    public synchronized void stop() {
        running = false;
        cancel(clusterListeners);
        subscriptions.values().forEach(this::cancel);
        subscriptions.clear();
    }

    private void cancel(List<Runnable> listeners) {
        for (Runnable cancel : listeners) {
            try {
                cancel.run();
            } catch (RuntimeException e) {
                log.warn("移除 Redis 集群监听器失败", e);
            }
        }
        listeners.clear();
    }

    @Override
    public <T> void publish(String channel, WebSocketMessage<T> message) {
        if (!running) {
            log.warn("集群消息代理未运行，消息未发送");
            return;
        }
        String name = channelPrefix + channel;
        var result = redisMessageManager.publish(name, message, Map.of(NODE_HEADER, nodeId));
        if (!result.isSuccess()) {
            log.error("发布集群消息失败: channel={}, error={}", name, result.getErrorMessage());
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized <T> void subscribe(String channel, Consumer<WebSocketMessage<T>> handler) {
        if (!running) {
            log.warn("集群消息代理未运行，订阅未生效");
            return;
        }
        Runnable cancel = redisMessageManager.getPubsubConsumer()
                .listen(channelPrefix + channel, false, WebSocketMessage.class, envelope -> {
                    if (running && envelope.getPayload() != null) {
                        handler.accept((WebSocketMessage<T>) envelope.getPayload());
                    }
                });
        subscriptions.computeIfAbsent(channel, key -> new ArrayList<>()).add(cancel);
    }

    @Override
    public synchronized void unsubscribe(String channel) {
        var listeners = subscriptions.remove(channel);
        if (listeners != null) {
            cancel(listeners);
        }
    }

    @Override
    public <T> void publishToUser(String userId, WebSocketMessage<T> message) {
        publish(USER + userId, message);
    }

    @Override
    public <T> void publishBroadcast(WebSocketMessage<T> message) {
        publish(BROADCAST, message);
    }

    @Override
    public <T> void publishToTopic(String topic, WebSocketMessage<T> message) {
        publish(TOPIC + topic, message);
    }

    @Override
    public boolean isAvailable() {
        return running && (localDelivery == null || redisMessageManager.getPubsubConsumer().isListening())
                && redisMessageManager.isPubSubAvailable();
    }
}
