package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.consumer.MessageConsumer;
import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.config.RedisMessagingProperties;
import io.nebula.messaging.redis.support.RedisMessageAddress;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import io.nebula.messaging.redis.stream.StreamRecovery.Delivery;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis Stream 消息消费者
 * <p>
 * 基于 Redis Stream 实现的可靠消息消费者。
 * 支持消费者组、消息确认、拉取模式等特性。
 * </p>
 */
@Slf4j
public class RedisStreamConsumer<T> implements MessageConsumer<T> {

    private final StringRedisTemplate redisTemplate;
    private final RedisMessagingProperties properties;
    private final RedisMessageSerializer serializer;
    private final StreamMessageListenerContainer<String, ObjectRecord<String, String>> listenerContainer;
    private final Executor executor;

    private final Map<String, StreamSubscriptionInfo> subscriptions = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final DefaultConsumerStats stats = new DefaultConsumerStats();
    private final StreamRecovery recovery;
    private final AtomicBoolean preferNew = new AtomicBoolean();
    private ScheduledExecutorService scheduler;
    private volatile ConsumerConfig config = new DefaultConsumerConfig();

    private final String consumerGroup;
    private final String consumerName;

    public RedisStreamConsumer(StringRedisTemplate redisTemplate,
                               RedisMessagingProperties properties,
                               RedisMessageSerializer serializer,
                               StreamMessageListenerContainer<String, ObjectRecord<String, String>> listenerContainer,
                               Executor executor) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.serializer = serializer;
        this.listenerContainer = listenerContainer;
        this.executor = executor;
        this.consumerGroup = properties.getStream().getConsumerGroup();
        this.consumerName = properties.getStream().getConsumerNamePrefix() + UUID.randomUUID().toString().substring(0, 8);
        this.recovery = new StreamRecovery(redisTemplate, consumerGroup, consumerName);
    }

    @Override
    public void subscribe(String topic, MessageHandler<T> handler) {
        register(topic, null, handler);
    }

    private synchronized void register(String topic, String tag, MessageHandler<T> handler) {
        var existing = subscriptions.get(topic);
        if (existing != null && !Objects.equals(existing.tag, tag)) {
            throw new IllegalStateException("同一流不能同时使用不同标签条件，请先取消原订阅: " + topic);
        }
        StreamKeys keys = new StreamKeys(buildStreamKey(topic));
        var info = new StreamSubscriptionInfo(topic, keys, tag, handler);
        recovery.initialize(keys);
        unsubscribe(topic);
        subscriptions.put(topic, info);
        try {
            if (!paused.get()) {
                info.listen();
            }
            if (scheduler == null) {
                scheduler = Executors.newSingleThreadScheduledExecutor(
                        Thread.ofPlatform().daemon().name("nebula-stream-" + consumerName).factory());
                long interval = pollMillis();
                scheduler.scheduleWithFixedDelay(this::pollSubscriptions, interval, interval, TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException e) {
            unsubscribe(topic);
            throw e;
        }
    }

    @Override
    public void subscribe(String topic, String queue, MessageHandler<T> handler) {
        String combinedTopic = RedisMessageAddress.name(topic, queue);
        subscribe(combinedTopic, handler);
    }

    @Override
    public void subscribeWithTag(String topic, String tag, MessageHandler<T> handler) {
        register(topic, Objects.requireNonNull(tag, "tag"), handler);
    }

    @Override
    public synchronized void unsubscribe(String topic) {
        StreamSubscriptionInfo info = subscriptions.remove(topic);
        if (info != null) {
            info.cancel();
        }
        if (subscriptions.isEmpty() && scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
    }

    @Override
    public void unsubscribe(String topic, String queue) {
        String combinedTopic = RedisMessageAddress.name(topic, queue);
        unsubscribe(combinedTopic);
    }

    @Override
    public List<Message<T>> pull(String topic, int maxCount, Duration timeout) {
        if (maxCount <= 0 || paused.get()) {
            return List.of();
        }
        long deadline = System.nanoTime() + Math.max(0, timeout.toNanos());
        StreamKeys keys = new StreamKeys(buildStreamKey(topic));
        List<Message<T>> messages = new ArrayList<>();
        try {
            recovery.initialize(keys);
            // 上次返回了重投消息时，先尝试读取新消息，防止单条拉取被反复拒绝的消息占满。
            if (preferNew.getAndSet(false)) {
                readNew(keys.stream(), messages, maxCount, 0);
                if (!messages.isEmpty()) {
                    return messages;
                }
            }
            String cursor = "";
            do {
                int limit = Math.min(maxCount, batchSize());
                var page = recovery.recover(keys, cursor, limit, config);
                long dueIn = page.delayed() ? promote(keys) : Long.MAX_VALUE;
                cursor = page.cursor();
                for (Delivery delivery : page.deliveries()) {
                    decode(keys.stream(), delivery, messages);
                }
                if (!messages.isEmpty()) {
                    preferNew.set(true);
                }
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                long block = Math.min(Math.min(remaining, dueIn), Math.min(pollMillis(), page.nextCheckMillis()));
                if (messages.size() < maxCount) {
                    readNew(keys.stream(), messages, maxCount - messages.size(),
                            messages.isEmpty() && cursor.isEmpty() ? block : 0);
                }
                if (!messages.isEmpty() || remaining <= 0) {
                    break;
                }
            } while (!paused.get() && System.nanoTime() < deadline && !Thread.currentThread().isInterrupted());
        } catch (RuntimeException e) {
            log.error("拉取 Stream 消息失败: topic={}, group={}", topic, consumerGroup, e);
        }
        return messages;
    }

    private void readNew(String key, List<Message<T>> messages, int count, long blockMillis) {
        var options = StreamReadOptions.empty().count(count);
        // Redis BLOCK 0 表示无限等待，非阻塞读取必须省略 BLOCK。
        if (blockMillis > 0) {
            options = options.block(Duration.ofMillis(blockMillis));
        }
        var records = redisTemplate.opsForStream().read(String.class, Consumer.from(consumerGroup, consumerName),
                options, StreamOffset.create(key, ReadOffset.lastConsumed()));
        if (records != null) {
            for (ObjectRecord<String, String> record : records) {
                decode(key, new Delivery(record.getId().getValue(), record.getValue(), 1), messages);
            }
        }
    }

    private void decode(String stream, Delivery delivery, List<Message<T>> messages) {
        try {
            messages.add(recovery.decode(stream, delivery, serializer, null));
        } catch (RuntimeException e) {
            log.error("Stream 消息反序列化失败，保留待确认记录: stream={}, id={}", stream, delivery.recordId(), e);
        }
    }

    @Override
    public Message<T> pullOne(String topic, Duration timeout) {
        List<Message<T>> messages = pull(topic, 1, timeout);
        return messages.isEmpty() ? null : messages.get(0);
    }

    @Override
    public CompletableFuture<List<Message<T>>> pullAsync(String topic, int maxCount, Duration timeout) {
        return CompletableFuture.supplyAsync(() -> pull(topic, maxCount, timeout), executor);
    }

    @Override
    public boolean ack(Message<T> message) {
        return settle(message, "ack");
    }

    @Override
    public boolean nack(Message<T> message, boolean requeue) {
        return settle(message, requeue ? "release" : "reject");
    }

    private boolean settle(Message<T> message, String action) {
        try {
            return recovery.settle(message, action, config);
        } catch (RuntimeException e) {
            log.error("Stream 确认失败: group={}, action={}, id={}", consumerGroup, action, message.getId(), e);
            return false;
        }
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            if (!listenerContainer.isRunning()) {
                listenerContainer.start();
            }
            log.info("Redis Stream 消息消费者已启动, consumerGroup={}, consumerName={}", consumerGroup, consumerName);
        }
    }

    @Override
    public synchronized void stop() {
        running.set(false);
        for (String topic : List.copyOf(subscriptions.keySet())) {
            unsubscribe(topic);
        }
        paused.set(false);
    }

    @Override
    public synchronized void pause() {
        if (paused.compareAndSet(false, true)) {
            subscriptions.values().forEach(StreamSubscriptionInfo::cancel);
        }
    }

    @Override
    public synchronized void resume() {
        if (paused.compareAndSet(true, false)) {
            subscriptions.values().forEach(StreamSubscriptionInfo::listen);
        }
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
     * 获取消费者名称
     */
    public String getConsumerName() {
        return consumerName;
    }

    /**
     * 获取消费者组名称
     */
    public String getConsumerGroup() {
        return consumerGroup;
    }

    private long promote(StreamKeys keys) {
        try {
            return StreamDelay.promote(redisTemplate, keys, batchSize(), properties.getStream().getMaxLen());
        } catch (RuntimeException e) {
            log.error("延迟消息投递失败，保留待投递数据: stream={}", keys.stream(), e);
            return pollMillis();
        }
    }

    private long pollMillis() {
        return Math.max(1, properties.getStream().getPollTimeout());
    }

    private int batchSize() {
        return Math.max(1, properties.getStream().getBatchSize());
    }

    private String buildStreamKey(String topic) {
        return RedisMessageAddress.stream(properties.getChannelPrefix(), topic);
    }

    private void pollSubscriptions() {
        if (!paused.get() && listenerContainer.isRunning()) {
            subscriptions.values().forEach(StreamSubscriptionInfo::poll);
        }
    }

    private final class StreamSubscriptionInfo {
        private final String topic;
        private final StreamKeys keys;
        private final String tag;
        private final MessageHandler<T> handler;
        private final Class<T> payloadType;
        private final AtomicBoolean polling = new AtomicBoolean();
        private volatile Subscription subscription;
        private String cursor = "";

        StreamSubscriptionInfo(String topic, StreamKeys keys, String tag, MessageHandler<T> handler) {
            this.topic = topic;
            this.tag = tag;
            this.keys = keys;
            this.handler = handler;
            this.payloadType = handler.getMessageType();
        }

        void listen() {
            subscription = listenerContainer.receive(Consumer.from(consumerGroup, consumerName),
                    StreamOffset.create(keys.stream(), ReadOffset.lastConsumed()), record -> {
                        if (!paused.get() && subscriptions.get(topic) == this) {
                            dispatch(new Delivery(record.getId().getValue(), record.getValue(), 1));
                        }
                    });
        }

        void cancel() {
            Subscription current = subscription;
            subscription = null;
            if (current != null) {
                listenerContainer.remove(current);
            }
        }

        private boolean active() {
            Subscription current = subscription;
            return !paused.get() && subscriptions.get(topic) == this && current != null && current.isActive();
        }

        void poll() {
            if (!active() || !polling.compareAndSet(false, true)) {
                return;
            }
            try {
                executor.execute(() -> {
                    try {
                        if (active()) {
                            var page = recovery.recover(keys, cursor, batchSize(), config);
                            if (page.delayed() && active()) {
                                promote(keys);
                            }
                            cursor = page.cursor();
                            for (Delivery delivery : page.deliveries()) {
                                if (!active()) {
                                    break;
                                }
                                dispatch(delivery);
                            }
                        }
                    } catch (RuntimeException e) {
                        log.error("Stream 恢复失败: stream={}, group={}", keys.stream(), consumerGroup, e);
                    } finally {
                        polling.set(false);
                    }
                });
            } catch (RuntimeException e) {
                polling.set(false);
                log.error("无法调度 Stream 恢复: stream={}", keys.stream(), e);
            }
        }

        private void dispatch(Delivery delivery) {
            stats.incrementProcessing();
            long start = System.currentTimeMillis();
            try {
                Message<T> message;
                if (tag == null) {
                    message = recovery.decode(keys.stream(), delivery, serializer, payloadType);
                } else {
                    message = serializer.deserializeTagged(delivery.body(), payloadType, tag);
                    if (message == null) {
                        // 本组过滤的记录不交给业务，手动确认模式下也由框架结清。
                        if (!ack(recovery.receipt(keys.stream(), delivery, new Message<>()))) {
                            stats.recordFailure();
                        }
                        return;
                    }
                    recovery.receipt(keys.stream(), delivery, message);
                }
                handler.handle(message);
                String disposition = message.getHeaders().get("_disposition");
                if (disposition != null && !"ack".equals(disposition)) {
                    stats.recordFailure();
                    return;
                }
                if (config.isAutoAck() && disposition == null && !ack(message)) {
                    stats.recordFailure();
                    return;
                }
                stats.recordSuccess(System.currentTimeMillis() - start);
            } catch (Exception e) {
                stats.recordFailure();
                log.error("Stream 消息处理失败: stream={}, id={}", keys.stream(), delivery.recordId(), e);
            } finally {
                stats.decrementProcessing();
            }
        }
    }

    private static class DefaultConsumerConfig implements ConsumerConfig {
        private String consumerGroup = "default";
        private int concurrency = 1;
        private int batchSize = 10;
        private Duration consumeTimeout = Duration.ofSeconds(30);
        private boolean autoAck = true;
        private int maxRetries = 3;

        @Override public String getConsumerGroup() { return consumerGroup; }
        @Override public void setConsumerGroup(String consumerGroup) { this.consumerGroup = consumerGroup; }
        @Override public int getConcurrency() { return concurrency; }
        @Override public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
        @Override public int getBatchSize() { return batchSize; }
        @Override public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
        @Override public Duration getConsumeTimeout() { return consumeTimeout; }
        @Override public void setConsumeTimeout(Duration timeout) { this.consumeTimeout = timeout; }
        @Override public boolean isAutoAck() { return autoAck; }
        @Override public void setAutoAck(boolean autoAck) { this.autoAck = autoAck; }
        @Override public int getMaxRetries() { return maxRetries; }
        @Override public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    }

    private static class DefaultConsumerStats implements ConsumerStats {
        private final AtomicLong consumedCount = new AtomicLong(0);
        private final AtomicLong successCount = new AtomicLong(0);
        private final AtomicLong failedCount = new AtomicLong(0);
        private final AtomicLong totalElapsedTime = new AtomicLong(0);
        private final AtomicInteger processingCount = new AtomicInteger(0);
        private final long startTime = System.currentTimeMillis();

        void incrementProcessing() { processingCount.incrementAndGet(); }
        void decrementProcessing() { processingCount.decrementAndGet(); }
        void recordSuccess(long elapsedTime) {
            consumedCount.incrementAndGet();
            successCount.incrementAndGet();
            totalElapsedTime.addAndGet(elapsedTime);
        }
        void recordFailure() {
            consumedCount.incrementAndGet();
            failedCount.incrementAndGet();
        }

        @Override public long getConsumedCount() { return consumedCount.get(); }
        @Override public long getSuccessCount() { return successCount.get(); }
        @Override public long getFailedCount() { return failedCount.get(); }
        @Override public double getSuccessRate() {
            long total = consumedCount.get();
            return total == 0 ? 1.0 : (double) successCount.get() / total;
        }
        @Override public double getAverageElapsedTime() {
            long success = successCount.get();
            return success == 0 ? 0 : (double) totalElapsedTime.get() / success;
        }
        @Override public int getProcessingCount() { return processingCount.get(); }
        @Override public long getStartTime() { return startTime; }
        @Override public void reset() {
            consumedCount.set(0);
            successCount.set(0);
            failedCount.set(0);
            totalElapsedTime.set(0);
        }
    }
}
