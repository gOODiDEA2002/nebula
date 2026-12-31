package io.nebula.messaging.redis.consumer;

import io.nebula.messaging.core.consumer.MessageConsumer;
import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.config.RedisMessagingProperties;
import io.nebula.messaging.redis.support.RedisMessageAddress;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.Topic;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Redis Pub/Sub 消息消费者
 * <p>
 * 基于 Redis Pub/Sub 实现的消息消费者。
 * 注意：Redis Pub/Sub 不支持消息确认、拉取模式等高级特性。
 * </p>
 */
@Slf4j
public class RedisMessageConsumer<T> implements MessageConsumer<T> {

    private final RedisMessageListenerContainer listenerContainer;
    private final RedisMessagingProperties properties;
    private final RedisMessageSerializer serializer;

    private enum Kind { TOPIC, QUEUE, TAG, PATTERN }

    private record SubscriptionKey(Kind kind, String topic, String selector) {}

    private final Map<SubscriptionKey, SubscriptionInfo> subscriptions = new LinkedHashMap<>();
    private final Set<SubscriptionInfo> independent = new LinkedHashSet<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final DefaultConsumerStats stats = new DefaultConsumerStats();
    private ConsumerConfig config = new DefaultConsumerConfig();

    public RedisMessageConsumer(RedisMessageListenerContainer listenerContainer,
                                RedisMessagingProperties properties,
                                RedisMessageSerializer serializer) {
        this.listenerContainer = listenerContainer;
        this.properties = properties;
        this.serializer = serializer;
    }

    @Override
    public void subscribe(String topic, MessageHandler<T> handler) {
        register(new SubscriptionKey(Kind.TOPIC, topic, null), handler);
    }

    @Override
    public void subscribe(String topic, String queue, MessageHandler<T> handler) {
        if (queue == null || queue.isBlank()) {
            subscribe(topic, handler);
        } else {
            register(new SubscriptionKey(Kind.QUEUE, topic, queue), handler);
        }
    }

    @Override
    public void subscribeWithTag(String topic, String tag, MessageHandler<T> handler) {
        register(new SubscriptionKey(Kind.TAG, topic, Objects.requireNonNull(tag, "tag")), handler);
    }

    /** 模式订阅（支持通配符）。 */
    public void subscribePattern(String pattern, MessageHandler<T> handler) {
        register(new SubscriptionKey(Kind.PATTERN, pattern, null), handler);
    }

    /** 注解处理器将回调提交给执行器后，需要在执行时再次核对本次分发资格。 */
    public interface ScopedHandler<P> extends MessageHandler<P> {
        void handle(Message<P> message, BooleanSupplier active);

        @Override
        default void handle(Message<P> message) {
            handle(message, () -> true);
        }
    }

    private void register(SubscriptionKey key, MessageHandler<T> handler) {
        String name = key.kind == Kind.QUEUE ? RedisMessageAddress.name(key.topic, key.selector) : key.topic;
        Class<T> type = handler.getMessageType();
        BiConsumer<Message<T>, BooleanSupplier> dispatch = handler instanceof ScopedHandler<T> scoped
                ? scoped::handle : (message, active) -> handler.handle(message);
        String channel = buildChannel(name);
        Topic target = key.kind == Kind.PATTERN ? new PatternTopic(channel) : new ChannelTopic(channel);
        var info = new SubscriptionInfo(name, target, active -> createMessageListener(key, type, dispatch, active));
        synchronized (this) {
            var old = subscriptions.get(key);
            if (running.get()) {
                if (old != null) detach(old);
                try {
                    attach(info);
                } catch (RuntimeException failure) {
                    // 原逻辑订阅仍保留，停止本轮，下一次启动按原订阅表重建。
                    stop();
                    throw failure;
                }
            }
            subscriptions.put(key, info);
        }
    }

    @Override
    public synchronized void unsubscribe(String topic) {
        for (SubscriptionKey key : List.copyOf(subscriptions.keySet())) {
            if (key.kind != Kind.QUEUE && key.topic.equals(topic)) {
                remove(key);
            }
        }
    }

    @Override
    public synchronized void unsubscribe(String topic, String queue) {
        if (queue == null || queue.isBlank()) {
            remove(new SubscriptionKey(Kind.TOPIC, topic, null));
        } else {
            remove(new SubscriptionKey(Kind.QUEUE, topic, queue));
        }
    }

    private void remove(SubscriptionKey key) {
        SubscriptionInfo info = subscriptions.remove(key);
        if (info != null) detach(info);
    }

    private void attach(SubscriptionInfo info) {
        // 监听器的身份同时标识本次启动和本次订阅。容器排队任务不能复用下一次绑定。
        Object token = new Object();
        info.listener = info.factory.apply(() -> running.get() && !paused.get() && info.active == token);
        try {
            listenerContainer.addMessageListener(info.listener, info.topic);
            info.active = token;
        } catch (RuntimeException failure) {
            detach(info);
            throw failure;
        }
    }

    private void detach(SubscriptionInfo info) {
        info.active = null;
        MessageListener listener = info.listener;
        info.listener = null;
        if (listener == null) return;
        try {
            listenerContainer.removeMessageListener(listener, info.topic);
        } catch (RuntimeException failure) {
            log.warn("Redis 监听器已失效，但容器解绑失败: topic={}", info.topicName, failure);
        }
    }

    private void detachAll() {
        subscriptions.values().forEach(this::detach);
        independent.forEach(this::detach);
    }

    @Override
    public List<Message<T>> pull(String topic, int maxCount, Duration timeout) {
        throw new UnsupportedOperationException("Redis Pub/Sub 不支持拉取模式，请使用 Redis Stream");
    }

    @Override
    public Message<T> pullOne(String topic, Duration timeout) {
        throw new UnsupportedOperationException("Redis Pub/Sub 不支持拉取模式，请使用 Redis Stream");
    }

    @Override
    public java.util.concurrent.CompletableFuture<List<Message<T>>> pullAsync(String topic, int maxCount, Duration timeout) {
        throw new UnsupportedOperationException("Redis Pub/Sub 不支持拉取模式，请使用 Redis Stream");
    }

    @Override
    public boolean ack(Message<T> message) {
        // Redis Pub/Sub 不需要确认
        log.debug("Redis Pub/Sub 不需要消息确认");
        return true;
    }

    @Override
    public boolean nack(Message<T> message, boolean requeue) {
        // Redis Pub/Sub 不支持 nack
        log.warn("Redis Pub/Sub 不支持消息拒绝/重新入队");
        return false;
    }

    @Override
    public synchronized void start() {
        if (running.get()) return;
        try {
            subscriptions.values().forEach(this::attach);
            independent.forEach(this::attach);
            if (!listenerContainer.isRunning()) {
                listenerContainer.start();
            }
        } catch (RuntimeException failure) {
            detachAll();
            throw failure;
        }
        running.set(true);
        log.info("Redis 消息消费者已启动");
    }

    @Override
    public synchronized void stop() {
        if (running.getAndSet(false)) {
            // 先禁止分发，再逐项解绑。共享容器及其他消费者保持运行。
            detachAll();
            log.info("Redis 消息消费者已停止");
        }
    }

    @Override
    public void pause() {
        paused.set(true);
        log.info("Redis 消息消费者已暂停");
    }

    @Override
    public void resume() {
        paused.set(false);
        log.info("Redis 消息消费者已恢复");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public boolean isPaused() {
        return paused.get();
    }

    @Override
    public void setConfig(ConsumerConfig config) {
        this.config = config;
    }

    @Override
    public ConsumerConfig getConfig() {
        return config;
    }

    @Override
    public ConsumerStats getStats() {
        return stats;
    }

    /**
     * 获取所有订阅
     *
     * @return 订阅信息映射
     */
    public synchronized Map<String, SubscriptionInfo> getSubscriptions() {
        Map<String, SubscriptionInfo> snapshot = new LinkedHashMap<>();
        subscriptions.forEach((key, info) -> {
            String name = key.kind == Kind.TAG ? key.topic + ":" + key.selector : info.topicName;
            while (snapshot.containsKey(name)) {
                name = key.kind + ":" + name;
            }
            snapshot.put(name, info);
        });
        return snapshot;
    }

    /** 消费者在运行且监听容器已完成订阅。 */
    public boolean isListening() {
        return isRunning() && !isPaused() && listenerContainer.isListening();
    }

    /**
     * 独立订阅并返回只移除当前监听器的取消操作，不覆盖按频道管理的业务订阅。
     */
    public synchronized <P> Runnable listen(String topic, boolean pattern, Class<P> payloadType, Consumer<Message<P>> handler) {
        String channel = buildChannel(topic);
        Topic target = pattern ? new PatternTopic(channel) : new ChannelTopic(channel);
        var key = new SubscriptionKey(pattern ? Kind.PATTERN : Kind.TOPIC, topic, null);
        Objects.requireNonNull(handler, "handler");
        var info = new SubscriptionInfo(topic, target, active ->
                createMessageListener(key, payloadType, (message, guard) -> handler.accept(message), active));
        if (running.get()) attach(info);
        independent.add(info);
        return () -> {
            synchronized (this) {
                if (independent.remove(info)) detach(info);
            }
        };
    }

    private boolean matches(SubscriptionKey key, byte[] channel, Message<Void> envelope) {
        String topic = envelope.getTopic();
        String queue = envelope.getQueue();
        if (topic == null || !buildChannel(RedisMessageAddress.name(topic, queue))
                .equals(new String(channel, StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("消息主题与 Redis 频道不匹配");
        }
        if (key.kind == Kind.PATTERN) {
            return true;
        }
        return key.topic.equals(topic) && (key.kind == Kind.QUEUE
                ? key.selector.equals(queue) : queue == null || queue.isBlank());
    }

    private <P> MessageListener createMessageListener(SubscriptionKey key, Class<P> payloadType,
            BiConsumer<Message<P>, BooleanSupplier> handler, BooleanSupplier active) {
        String topic = key.topic;
        String tag = key.kind == Kind.TAG ? key.selector : null;
        return (message, pattern) -> {
            if (!active.getAsBoolean()) return;
            stats.incrementProcessing();
            long startTime = System.currentTimeMillis();

            try {
                String json = new String(message.getBody(), StandardCharsets.UTF_8);
                // 同一物理频道可以承载多个逻辑地址，先核对信封再转换业务类型。
                if (!matches(key, message.getChannel(), serializer.deserialize(json, Void.class))) {
                    return;
                }
                Message<P> msg = tag == null ? serializer.deserialize(json, payloadType)
                        : serializer.deserializeTagged(json, payloadType, tag);
                if (tag != null && msg == null) {
                    return;
                }

                log.debug("收到消息: topic={}, messageId={}", topic, msg.getId());
                // 反序列化期间可能已停止或取消。最后一次校验通过后允许正在执行的业务自然退出。
                if (!active.getAsBoolean()) return;
                handler.accept(msg, active);

                long elapsed = System.currentTimeMillis() - startTime;
                stats.recordSuccess(elapsed);
            } catch (Exception e) {
                stats.recordFailure();
                log.error("消息处理失败: topic={}, error={}", topic, e.getMessage(), e);
            } finally {
                stats.decrementProcessing();
            }
        };
    }

    /**
     * 构建 Redis 频道名称
     */
    private String buildChannel(String topic) {
        return RedisMessageAddress.channel(properties.getChannelPrefix(), topic);
    }

    // ========== 内部类 ==========

    /**
     * 订阅信息
     */
    public static class SubscriptionInfo {
        final String topicName;
        final Topic topic;
        private final Function<BooleanSupplier, MessageListener> factory;
        private MessageListener listener;
        private volatile Object active;

        SubscriptionInfo(String topicName, Topic topic, Function<BooleanSupplier, MessageListener> factory) {
            this.topicName = topicName;
            this.topic = topic;
            this.factory = factory;
        }
    }

    /**
     * 默认消费者配置
     */
    private static class DefaultConsumerConfig implements ConsumerConfig {
        private String consumerGroup = "default";
        private int concurrency = 1;
        private int batchSize = 1;
        private Duration consumeTimeout = Duration.ofSeconds(30);
        private boolean autoAck = true;
        private int maxRetries = 3;

        @Override
        public String getConsumerGroup() {
            return consumerGroup;
        }

        @Override
        public void setConsumerGroup(String consumerGroup) {
            this.consumerGroup = consumerGroup;
        }

        @Override
        public int getConcurrency() {
            return concurrency;
        }

        @Override
        public void setConcurrency(int concurrency) {
            this.concurrency = concurrency;
        }

        @Override
        public int getBatchSize() {
            return batchSize;
        }

        @Override
        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        @Override
        public Duration getConsumeTimeout() {
            return consumeTimeout;
        }

        @Override
        public void setConsumeTimeout(Duration timeout) {
            this.consumeTimeout = timeout;
        }

        @Override
        public boolean isAutoAck() {
            return autoAck;
        }

        @Override
        public void setAutoAck(boolean autoAck) {
            this.autoAck = autoAck;
        }

        @Override
        public int getMaxRetries() {
            return maxRetries;
        }

        @Override
        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }
    }

    /**
     * 默认消费者统计
     */
    private static class DefaultConsumerStats implements ConsumerStats {
        private final AtomicLong consumedCount = new AtomicLong(0);
        private final AtomicLong successCount = new AtomicLong(0);
        private final AtomicLong failedCount = new AtomicLong(0);
        private final AtomicLong totalElapsedTime = new AtomicLong(0);
        private final AtomicInteger processingCount = new AtomicInteger(0);
        private final long startTime = System.currentTimeMillis();

        void incrementProcessing() {
            processingCount.incrementAndGet();
        }

        void decrementProcessing() {
            processingCount.decrementAndGet();
        }

        void recordSuccess(long elapsedTime) {
            consumedCount.incrementAndGet();
            successCount.incrementAndGet();
            totalElapsedTime.addAndGet(elapsedTime);
        }

        void recordFailure() {
            consumedCount.incrementAndGet();
            failedCount.incrementAndGet();
        }

        @Override
        public long getConsumedCount() {
            return consumedCount.get();
        }

        @Override
        public long getSuccessCount() {
            return successCount.get();
        }

        @Override
        public long getFailedCount() {
            return failedCount.get();
        }

        @Override
        public double getSuccessRate() {
            long total = consumedCount.get();
            return total == 0 ? 1.0 : (double) successCount.get() / total;
        }

        @Override
        public double getAverageElapsedTime() {
            long success = successCount.get();
            return success == 0 ? 0 : (double) totalElapsedTime.get() / success;
        }

        @Override
        public int getProcessingCount() {
            return processingCount.get();
        }

        @Override
        public long getStartTime() {
            return startTime;
        }

        @Override
        public void reset() {
            consumedCount.set(0);
            successCount.set(0);
            failedCount.set(0);
            totalElapsedTime.set(0);
        }
    }
}
