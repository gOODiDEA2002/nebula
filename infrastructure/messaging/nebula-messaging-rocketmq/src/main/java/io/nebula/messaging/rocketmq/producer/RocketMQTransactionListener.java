package io.nebula.messaging.rocketmq.producer;

import io.nebula.messaging.core.producer.MessageProducer.TransactionCallback;
import io.nebula.messaging.core.producer.MessageProducer.TransactionResult;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

import static org.apache.rocketmq.client.producer.LocalTransactionState.*;

/** 一个实例对应一个实际生产者组和一次启动周期。锁内仅更新状态，不调用业务代码。 */
final class RocketMQTransactionListener implements TransactionListener, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RocketMQTransactionListener.class);
    record Invocation(TransactionCallback callback, io.nebula.messaging.core.message.Message<?> message) {}
    private record Key(String topic, String id) {}
    private record Entry(LocalTransactionState state, long confirmedAt) {}
    private static final class Query {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        final CompletableFuture<LocalTransactionState> result = new CompletableFuture<>();
        Thread worker;
    }

    private final String group;
    private final RocketMQTransactionChecker checker;
    private final int capacity;
    private final long ttl;
    private final LongSupplier clock;
    private final LinkedHashMap<Key, Entry> states = new LinkedHashMap<>();
    private final Map<Key, Query> pending = new HashMap<>();
    private final ThreadPoolExecutor queries = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofVirtual().name("rocketmq-check-", 0).factory());
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("rocketmq-expiry").factory());
    private volatile boolean closed;

    RocketMQTransactionListener(String group, RocketMQTransactionChecker checker, int capacity, Duration ttl, LongSupplier clock) {
        if (capacity <= 0 || ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("事务终态容量和保留时间必须大于零");
        }
        this.group = group;
        this.checker = checker;
        this.capacity = capacity;
        this.ttl = ttl.toNanos();
        this.clock = clock;
        cleaner.scheduleWithFixedDelay(this::expire, 1, 1, TimeUnit.MINUTES);
    }

    private static Key key(Message msg) {
        if (msg == null || msg.getTopic() == null || msg.getTopic().isBlank()
                || msg.getTransactionId() == null || msg.getTransactionId().isBlank()) return null;
        return new Key(msg.getTopic(), msg.getTransactionId());
    }

    @Override
    public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
        Key key = key(msg);
        if (closed || key == null || !(arg instanceof Invocation call) || call.callback() == null) return ROLLBACK_MESSAGE;
        call.message().setId(key.id());
        try {
            return confirm(key, state(call.callback().executeLocalTransaction(call.message())));
        } catch (Exception failure) {
            log.warn("本地事务结果待确认，topic={}, transactionId={}", key.topic(), key.id(), failure);
            return UNKNOW;
        }
    }

    @Override
    public LocalTransactionState checkLocalTransaction(MessageExt msg) {
        Key key = key(msg);
        if (key == null) return UNKNOW;
        Query query;
        synchronized (this) {
            if (closed) return UNKNOW;
            expire();
            Entry hit = states.get(key);
            if (hit != null) return hit.state();
            if (checker == null) return UNKNOW;
            query = pending.get(key);
            if (query == null) {
                Query next = new Query();
                pending.put(key, next);
                try {
                    queries.execute(() -> resolve(key, next));
                } catch (RejectedExecutionException busy) {
                    pending.remove(key);
                    return UNKNOW;
                }
                query = next;
            }
        }
        try {
            return query.result.get(query.until - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            return UNKNOW;
        } catch (TimeoutException timeout) {
            synchronized (this) {
                if (query.worker != null) query.worker.interrupt();
            }
            // 未响应中断的查询继续占用原槽位，同一 ID 也不重复发起查询。
        }
        return UNKNOW;
    }

    private void resolve(Key key, Query query) {
        LocalTransactionState answer = UNKNOW;
        try {
            synchronized (this) {
                if (closed || System.nanoTime() >= query.until) return;
                query.worker = Thread.currentThread();
            }
            answer = state(checker.check(group, key.topic(), key.id()));
        } catch (Exception failure) {
            log.warn("事务回查失败，topic={}, transactionId={}", key.topic(), key.id(), failure);
        } finally {
            synchronized (this) {
                query.worker = null;
                pending.remove(key);
                query.result.complete(closed || System.nanoTime() >= query.until ? UNKNOW : confirm(key, answer));
            }
        }
    }

    private static LocalTransactionState state(TransactionResult result) {
        if (result == TransactionResult.COMMIT) return COMMIT_MESSAGE;
        if (result == TransactionResult.ROLLBACK) return ROLLBACK_MESSAGE;
        return UNKNOW;
    }

    private synchronized LocalTransactionState confirm(Key key, LocalTransactionState answer) {
        if (closed) return answer;
        expire();
        Entry existing = states.get(key);
        if (existing != null) return existing.state();
        if (answer != UNKNOW) {
            if (states.size() == capacity) states.pollFirstEntry();
            states.put(key, new Entry(answer, clock.getAsLong()));
            Query query = pending.get(key);
            if (query != null) query.result.complete(answer);
        }
        return answer;
    }

    synchronized void expire() {
        long now = clock.getAsLong();
        while (!states.isEmpty() && now - states.firstEntry().getValue().confirmedAt() >= ttl) states.pollFirstEntry();
    }

    synchronized int size() { return states.size(); }

    @Override public synchronized void close() {
        closed = true;
        pending.values().forEach(q -> q.result.complete(UNKNOW));
        pending.clear();
        states.clear();
        queries.shutdownNow();
        cleaner.shutdownNow();
    }
}
