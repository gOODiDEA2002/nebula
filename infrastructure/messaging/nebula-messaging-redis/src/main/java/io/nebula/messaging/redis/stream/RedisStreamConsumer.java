package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.consumer.MessageConsumer;
import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.config.RedisMessagingProperties;
import io.nebula.messaging.redis.stream.StreamRecovery.Delivery;
import io.nebula.messaging.redis.support.RedisMessageAddress;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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
    private final ThreadFactory readers;
    // 已退订的任务可能还在业务回调中。直至其退出，同一地址不能再启动另一个读取者。
    private final Map<String, Reader> workers = new ConcurrentHashMap<>();
    private final Executor executor;

    private final Map<String, StreamSubscriptionInfo> subscriptions = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final DefaultConsumerStats stats = new DefaultConsumerStats();
    private final StreamRecovery recovery;
    // 一批拉取已得到部分消息时先返回消息，在下一次拉取报告同批发生的缺组故障。
    private final Set<String> deferredFailures = ConcurrentHashMap.newKeySet();
    // 每个消费者固定一个组。只在同一流的单页非阻塞扫描期间串行，不在锁内等待新消息。
    private static final class Scan {
        final String boundary;
        String cursor = "";
        long revision;

        Scan(String boundary) {
            this.boundary = boundary;
        }
    }

    // 一轮从共享位置出发，先扫到尾，再从启用边界扫至出发点（含）。并发拉取各自保留范围。
    private final class ScanRound {
        private String start;
        private String cursor;
        private String upper = "+";
        private long revision;

        StreamRecovery.Page next(Scan scan, StreamKeys keys, int maxCount) {
            int size = batchSize();
            synchronized (scan) {
                if (start == null) {
                    start = cursor = scan.cursor;
                    revision = scan.revision;
                }
                var page = recovery.recover(keys, cursor, upper, size, Math.min(maxCount, size), config);
                cursor = page.cursor();
                // 其他调用已推进时，本轮仍可完成，但不能回写过期的位置。
                if (scan.revision == revision) {
                    scan.cursor = cursor;
                    revision = ++scan.revision;
                }
                return page;
            }
        }

        boolean advance() {
            if (!cursor.isEmpty()) return true;
            if (start.isEmpty() || !upper.equals("+")) return false;
            upper = start;
            return true;
        }
    }

    private final java.util.LinkedHashMap<String, Scan> scans = new java.util.LinkedHashMap<>(16, .75f, true);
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
        // 保留原构造方法，外部容器由应用管理。读取任务使用自身的取消标记和有限阻塞时间。
        this(redisTemplate, properties, serializer, executor, Thread.ofVirtual().name("nebula-stream-reader-", 0).factory());
    }

    RedisStreamConsumer(StringRedisTemplate redisTemplate, RedisMessagingProperties properties,
                        RedisMessageSerializer serializer, Executor executor, ThreadFactory readers) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.serializer = serializer;
        this.readers = readers;
        this.executor = executor;
        this.consumerGroup = properties.getStream().getConsumerGroup();
        this.consumerName = properties.getStream().getConsumerNamePrefix() + UUID.randomUUID().toString().substring(0, 8);
        this.recovery = new StreamRecovery(redisTemplate, consumerGroup, consumerName);
    }

    @Override
    public void subscribe(String topic, MessageHandler<T> handler) {
        register(topic, null, null, handler);
    }

    private void register(String topic, String queue, String tag, MessageHandler<T> handler) {
        StreamKeys keys = new StreamKeys(buildStreamKey(topic, queue));
        var info = new StreamSubscriptionInfo(keys, tag, handler);
        recovery.initialize(keys);
        Reader old;
        synchronized (this) {
            var existing = subscriptions.get(keys.stream());
            if (existing != null && !Objects.equals(existing.tag, tag)) {
                throw new IllegalStateException("同一流不能同时使用不同标签条件，请先取消原订阅: " + topic);
            }
            old = workers.get(keys.stream());
            if (old != null) {
                old.cancel();
            }
            subscriptions.put(keys.stream(), info);
            activate(info);
        }
        if (old != null) {
            awaitExit(List.of(old));
        }
    }

    // 调用者持有本消费者的生命周期锁。旧任务退出时重新检查最新订阅。
    private void activate(StreamSubscriptionInfo info) {
        if (!running.get() || paused.get() || info.failed || workers.containsKey(info.keys.stream())) {
            return;
        }
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("nebula-stream-" + consumerName).factory());
            scheduler.scheduleWithFixedDelay(this::pollSubscriptions, pollMillis(), pollMillis(), TimeUnit.MILLISECONDS);
        }
        var worker = new Reader(info);
        workers.put(info.keys.stream(), worker);
        try {
            worker.thread.start();
        } catch (RuntimeException | Error failure) {
            workers.remove(info.keys.stream(), worker);
            info.failed = true;
            throw failure;
        }
    }

    @Override
    public void subscribe(String topic, String queue, MessageHandler<T> handler) {
        register(topic, queue, null, handler);
    }

    @Override
    public void subscribeWithTag(String topic, String tag, MessageHandler<T> handler) {
        register(topic, null, Objects.requireNonNull(tag, "tag"), handler);
    }

    @Override
    public void unsubscribe(String topic) {
        unsubscribe(topic, null);
    }

    @Override
    public void unsubscribe(String topic, String queue) {
        String stream = buildStreamKey(topic, queue);
        Reader old;
        synchronized (this) {
            subscriptions.remove(stream);
            old = workers.get(stream);
            if (old != null) {
                old.cancel();
            }
            if (subscriptions.isEmpty()) {
                shutdownScheduler();
            }
        }
        if (old != null) {
            awaitExit(List.of(old));
        }
    }

    private void shutdownScheduler() {
        if (scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
    }

    @Override
    public List<Message<T>> pull(String topic, int maxCount, Duration timeout) {
        checkLegacyTopic(topic);
        return pull(topic, null, maxCount, timeout);
    }

    private static void checkLegacyTopic(String topic) {
        if (topic.contains(":")) {
            throw new IllegalArgumentException("地址含冒号，请使用独立的 topic 和 queue 参数，纯主题传 queue=null");
        }
    }

    /** 显式区分含冒号的主题与队列，空队列表示纯主题。 */
    public List<Message<T>> pull(String topic, String queue, int maxCount, Duration timeout) {
        if (maxCount <= 0 || paused.get()) {
            return List.of();
        }
        long deadline = System.nanoTime() + Math.max(0, timeout.toNanos());
        StreamKeys keys = new StreamKeys(buildStreamKey(topic, queue));
        if (deferredFailures.remove(keys.stream())) {
            throw new IllegalStateException("上次拉取期间 Stream 消费组不可用: " + keys.stream() + "/" + consumerGroup);
        }
        List<Message<T>> messages = new ArrayList<>();
        try {
            String boundary = recovery.initialize(keys);
            // 上次返回了重投消息时，先尝试读取新消息，防止单条拉取被反复拒绝的消息占满。
            if (preferNew.getAndSet(false)) {
                readNew(keys.stream(), messages, maxCount, 0);
                if (!messages.isEmpty()) {
                    return messages;
                }
            }
            Scan scan;
            synchronized (scans) {
                scan = scans.compute(keys.stream(), (key, existing) ->
                        existing != null && boundary.equals(existing.boundary) ? existing : new Scan(boundary));
                if (scans.size() > 1024) scans.pollFirstEntry();
            }
            ScanRound round = new ScanRound();
            long wakeAt = deadline;
            do {
                var page = round.next(scan, keys, maxCount);
                for (Delivery delivery : page.deliveries()) {
                    decode(keys.stream(), delivery, messages);
                }
                if (!messages.isEmpty()) {
                    preferNew.set(true);
                }
                // 搬运前若消费组丢失，已认领的记录仍应交给调用方。
                long dueIn = page.delayed() ? promote(keys) : Long.MAX_VALUE;
                long now = System.nanoTime();
                // 前页未到期的消息可能比尾页更早可领。各页共用入口的截止时间。
                long nextCheck = TimeUnit.MILLISECONDS.toNanos(Math.min(dueIn, page.nextCheckMillis()));
                if (nextCheck < wakeAt - now) wakeAt = now + nextCheck;
                boolean more = round.advance();
                if (messages.size() < maxCount) {
                    long block = Math.min(pollMillis(), TimeUnit.NANOSECONDS.toMillis(wakeAt - now));
                    readNew(keys.stream(), messages, maxCount - messages.size(),
                            messages.isEmpty() && !more ? block : 0);
                }
                if (!messages.isEmpty() || now >= deadline) break;
                if (!more) {
                    round = new ScanRound();
                    wakeAt = deadline;
                }
            } while (!paused.get() && System.nanoTime() < deadline && !Thread.currentThread().isInterrupted());
        } catch (RuntimeException e) {
            log.error("拉取 Stream 消息失败: topic={}, group={}", topic, consumerGroup, e);
            if (requiresRepair(e)) {
                synchronized (scans) { scans.remove(keys.stream()); }
                if (messages.isEmpty()) {
                    throw new IllegalStateException("Stream 消费组不可用: " + keys.stream() + "/" + consumerGroup, e);
                }
                deferredFailures.add(keys.stream());
            }
        }
        return messages;
    }

    private void readNew(String key, List<Message<T>> messages, int count, long blockMillis) {
        for (var record : readRecords(key, count, blockMillis)) {
            decode(key, delivery(record), messages);
        }
        if (!messages.isEmpty()) {
            recovery.verify(new StreamKeys(key));
        }
    }

    private Delivery delivery(ObjectRecord<String, String> record) {
        return new Delivery(record.getId().getValue(), record.getValue(), 1);
    }

    List<ObjectRecord<String, String>> readRecords(String key, int count, long blockMillis) {
        var options = StreamReadOptions.empty().count(count);
        // Redis BLOCK 0 表示无限等待，非阻塞读取必须省略 BLOCK。
        if (blockMillis > 0) {
            options = options.block(Duration.ofMillis(blockMillis));
        }
        var records = redisTemplate.opsForStream().read(String.class, Consumer.from(consumerGroup, consumerName),
                options, StreamOffset.create(key, ReadOffset.lastConsumed()));
        return records == null ? List.of() : records;
    }

    // 驱动可能把 Lua 和 XREADGROUP 错误包在多层异常中。
    private static boolean requiresRepair(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.startsWith("NOGROUP ") || message.startsWith("NOPERM ") || message.startsWith("WRONGTYPE ")
                    || message.contains("ACL failure in script")
                    || message.contains("Invalid stream ID specified")
                    || message.contains("invalid stream recovery boundary")
                    || message.contains("missing stream recovery boundary"))) {
                return true;
            }
        }
        return false;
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

    public Message<T> pullOne(String topic, String queue, Duration timeout) {
        List<Message<T>> messages = pull(topic, queue, 1, timeout);
        return messages.isEmpty() ? null : messages.getFirst();
    }

    @Override
    public CompletableFuture<List<Message<T>>> pullAsync(String topic, int maxCount, Duration timeout) {
        try {
            checkLegacyTopic(topic);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }
        return CompletableFuture.supplyAsync(() -> pull(topic, maxCount, timeout), executor);
    }

    public CompletableFuture<List<Message<T>>> pullAsync(String topic, String queue, int maxCount, Duration timeout) {
        return CompletableFuture.supplyAsync(() -> pull(topic, queue, maxCount, timeout), executor);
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
    public synchronized void start() {
        if (running.compareAndSet(false, true)) {
            subscriptions.values().forEach(this::activate);
            log.info("Redis Stream 消息消费者已启动, consumerGroup={}, consumerName={}", consumerGroup, consumerName);
        }
    }

    @Override
    public void stop() {
        List<Reader> old;
        synchronized (this) {
            running.set(false);
            subscriptions.clear();
            synchronized (scans) { scans.clear(); }
            paused.set(false);
            shutdownScheduler();
            old = cancelAll();
        }
        awaitExit(old);
    }

    @Override
    public void pause() {
        List<Reader> old;
        synchronized (this) {
            paused.set(true);
            old = cancelAll();
        }
        awaitExit(old);
    }

    private List<Reader> cancelAll() {
        var old = List.copyOf(workers.values());
        old.forEach(Reader::cancel);
        return old;
    }

    private void awaitExit(List<Reader> old) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pollMillis()) + TimeUnit.SECONDS.toNanos(1);
        for (var worker : old) {
            if (worker.thread == Thread.currentThread()) {
                continue;
            }
            try {
                if (!worker.thread.join(Duration.ofNanos(deadline - System.nanoTime()))) {
                    log.warn("Stream 读取任务退出超时: stream={}, group={}, state={}, stack={}",
                            worker.info.keys.stream(), consumerGroup, worker.thread.getState(),
                            (Object) worker.thread.getStackTrace());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public synchronized void resume() {
        if (paused.compareAndSet(true, false)) {
            subscriptions.values().forEach(this::activate);
        }
    }

    @Override
    public boolean isRunning() {
        return running.get() && subscriptions.values().stream().noneMatch(info -> info.failed);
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
            return StreamDelay.promote(redisTemplate, keys, batchSize(), properties.getStream().getMaxLen(), consumerGroup);
        } catch (RuntimeException e) {
            if (requiresRepair(e)) {
                throw e;
            }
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

    private String buildStreamKey(String topic, String queue) {
        return RedisMessageAddress.stream(properties.getChannelPrefix(), topic, queue);
    }

    private void pollSubscriptions() {
        workers.values().forEach(Reader::poll);
    }

    private final class Reader implements Runnable {
        private final StreamSubscriptionInfo info;
        private final Thread thread;
        private final AtomicBoolean polling = new AtomicBoolean();
        private final AtomicBoolean scanRequested = new AtomicBoolean();
        private volatile boolean cancelled;
        private volatile boolean verified;
        private boolean reading;
        private String cursor = "";

        Reader(StreamSubscriptionInfo info) {
            this.info = info;
            this.thread = readers.newThread(this);
        }

        // 读取和分发之间切换状态时与取消互斥，避免打断业务回调或确认。
        synchronized void cancel() {
            cancelled = true;
            notifyAll();
            if (reading) {
                thread.interrupt();
            }
        }

        private boolean active() {
            return !cancelled && running.get() && !paused.get() && subscriptions.get(info.keys.stream()) == info;
        }

        @Override
        public void run() {
            try {
                while (active()) {
                    try {
                        // 领取、分发和本次自动结算只在此线程进行，重投之间给新消息一次读取机会。
                        boolean more = recoverOne();
                        for (var record : readBatch(more ? 0 : pollMillis())) {
                            var item = delivery(record);
                            if (active()) {
                                try {
                                    // 阻塞读取期间边界可能已丢失。
                                    recovery.verify(info.keys);
                                } catch (RuntimeException failure) {
                                    giveBack(item);
                                    throw failure;
                                }
                            }
                            info.dispatch(this, item);
                        }
                    } catch (RuntimeException e) {
                        if (!active()) {
                            return;
                        }
                        if (requiresRepair(e)) {
                            fail(e);
                            return;
                        }
                        verified = false;
                        log.warn("Stream 读取中断，稍后复查消费组: stream={}, group={}", info.keys.stream(), consumerGroup, e);
                        synchronized (this) {
                            if (active()) {
                                wait(pollMillis());
                            }
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                synchronized (RedisStreamConsumer.this) {
                    workers.remove(info.keys.stream(), this);
                    if (!cancelled) {
                        info.failed = true;
                    }
                    var next = subscriptions.get(info.keys.stream());
                    if (next != null) {
                        activate(next);
                    }
                }
            }
        }

        private List<ObjectRecord<String, String>> readBatch(long blockMillis) {
            synchronized (this) {
                if (!active()) {
                    return List.of();
                }
                reading = true;
            }
            try {
                if (!verified) {
                    recovery.verify(info.keys);
                    verified = true;
                }
                return active() ? readRecords(info.keys.stream(), 1, blockMillis) : List.of();
            } finally {
                synchronized (this) {
                    reading = false;
                }
            }
        }

        // 与 cancel 互斥。从这里开始由回调或标签过滤负责结算。
        private synchronized boolean beginDispatch() {
            return active();
        }

        private void giveBack(Delivery delivery) {
            boolean interrupted = Thread.interrupted();
            try {
                if (!recovery.returnUnread(info.keys, delivery, config)) {
                    log.warn("未分发消息已失去归还资格: stream={}, group={}, id={}",
                            info.keys.stream(), consumerGroup, delivery.recordId());
                }
            } catch (RuntimeException e) {
                log.error("未分发消息归还结果不明: stream={}, group={}, id={}",
                        info.keys.stream(), consumerGroup, delivery.recordId(), e);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void fail(RuntimeException e) {
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                info.failed = true;
                cancel();
            }
            log.error("Stream 消费组不可用，修复后请重新订阅: stream={}, group={}", info.keys.stream(), consumerGroup, e);
        }

        void poll() {
            if (!active() || !verified || !polling.compareAndSet(false, true)) {
                return;
            }
            try {
                executor.execute(this::maintain);
            } catch (RuntimeException e) {
                polling.set(false);
                log.error("无法调度 Stream 恢复: stream={}", info.keys.stream(), e);
            }
        }

        private boolean recoverOne() {
            if (!verified || !scanRequested.getAndSet(false) || !active()) {
                return false;
            }
            var page = recovery.recoverOne(info.keys, cursor, batchSize(), config);
            cursor = page.cursor();
            if (page.deliveries().isEmpty()) {
                return false;
            }
            info.dispatch(this, page.deliveries().getFirst());
            if (!cursor.isEmpty()) {
                scanRequested.set(true);
                return true;
            }
            return false;
        }

        private void maintain() {
            try {
                if (active() && verified) {
                    // 慢回调期间仍可搬运到期记录，但不能提前认领下一条。
                    scanRequested.set(true);
                    promote(info.keys);
                }
            } catch (RuntimeException e) {
                if (requiresRepair(e)) {
                    fail(e);
                } else {
                    log.error("Stream 恢复失败: stream={}, group={}", info.keys.stream(), consumerGroup, e);
                }
            } finally {
                polling.set(false);
            }
        }
    }

    private final class StreamSubscriptionInfo {
        private final StreamKeys keys;
        private final String tag;
        private final MessageHandler<T> handler;
        private final Class<T> payloadType;
        private volatile boolean failed;

        StreamSubscriptionInfo(StreamKeys keys, String tag, MessageHandler<T> handler) {
            this.tag = tag;
            this.keys = keys;
            this.handler = handler;
            this.payloadType = handler.getMessageType();
        }

        private void dispatch(Reader reader, Delivery delivery) {
            if (!reader.active()) {
                reader.giveBack(delivery);
                return;
            }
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
                        if (!reader.beginDispatch()) {
                            reader.giveBack(delivery);
                            return;
                        }
                        if (!ack(recovery.receipt(keys.stream(), delivery, new Message<>()))) {
                            stats.recordFailure();
                        }
                        return;
                    }
                    recovery.receipt(keys.stream(), delivery, message);
                }
                if (!reader.beginDispatch()) {
                    reader.giveBack(delivery);
                    return;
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
