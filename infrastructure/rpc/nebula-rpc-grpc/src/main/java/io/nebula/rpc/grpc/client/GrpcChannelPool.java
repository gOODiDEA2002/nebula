package io.nebula.rpc.grpc.client;

import io.grpc.ManagedChannel;
import io.nebula.rpc.grpc.config.GrpcRpcProperties.ClientConfig;
import io.nebula.rpc.grpc.proto.GenericRpcServiceGrpc.GenericRpcServiceBlockingStub;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 默认通道和按地址复用的动态通道。只在登记使用、切换和摘除条目时同步，
 * RPC、重试和关闭等待均在锁外执行。
 */
@Slf4j
final class GrpcChannelPool implements AutoCloseable {
    static final class Entry {
        final String address;
        final ManagedChannel channel;
        final GenericRpcServiceBlockingStub stub;
        private int users;
        private long idleSince;

        Entry(String address, ManagedChannel channel, GenericRpcServiceBlockingStub stub) {
            this.address = address;
            this.channel = channel;
            this.stub = stub;
        }
    }

    private final Function<String, Entry> factory;
    private final LongSupplier ticker;
    private final long idleNanos;
    private final long cleanupNanos;
    private final int maxIdle;
    private final long shutdownNanos;
    private final Map<String, Entry> targets = new HashMap<>();
    // 按最后一次调用结束的顺序排列，仅包含在用次数为零的动态通道。
    private final LinkedHashSet<Entry> idle = new LinkedHashSet<>();
    // 已摘除但仍有调用或尚未终止的通道，也要纳入客户端整体关闭期限。
    private final Set<Entry> retired = new HashSet<>();
    private final CountDownLatch stopRetries = new CountDownLatch(1);
    private ScheduledExecutorService cleaner;
    private Entry current;
    private boolean closed;

    GrpcChannelPool(ClientConfig config, LongSupplier ticker, Function<String, Entry> factory) {
        this.factory = factory;
        this.ticker = ticker;
        idleNanos = nanos(config.getTargetIdleTimeout(), "target-idle-timeout");
        cleanupNanos = nanos(config.getTargetCleanupInterval(), "target-cleanup-interval");
        shutdownNanos = nanos(config.getShutdownTimeout(), "shutdown-timeout");
        maxIdle = config.getMaxIdleTargets();
        if (cleanupNanos == 0 || maxIdle < 0) {
            throw new IllegalArgumentException("target-cleanup-interval 必须大于零，max-idle-targets 不能为负数");
        }
        current = factory.apply(config.getTarget());
    }

    private static long nanos(Duration duration, String name) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException(name + " 不能为空或负数");
        }
        return duration.toNanos();
    }

    synchronized void checkOpen() {
        if (closed) {
            throw new IllegalStateException("gRPC 客户端已关闭");
        }
    }

    synchronized String address() {
        return current.address;
    }

    synchronized Entry acquireDefault() {
        checkOpen();
        current.users++;
        return current;
    }

    synchronized Entry acquireTarget(String address) {
        checkOpen();
        if (cleaner == null) {
            cleaner = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("nebula-grpc-channel-cleaner").factory());
            cleaner.scheduleWithFixedDelay(this::cleanIdle, cleanupNanos, cleanupNanos, TimeUnit.NANOSECONDS);
        }
        Entry entry = targets.computeIfAbsent(address, factory);
        if (entry.users++ == 0) {
            idle.remove(entry);
        }
        return entry;
    }

    void release(Entry entry) {
        Entry toClose;
        synchronized (this) {
            if (--entry.users > 0) {
                return;
            }
            if (closed || retired.contains(entry)) {
                toClose = entry;
            } else if (entry == current) {
                return;
            } else {
                entry.idleSince = ticker.getAsLong();
                idle.add(entry);
                if (idle.size() <= maxIdle) {
                    return;
                }
                discardTerminated();
                toClose = retireOldest();
            }
        }
        shutdown(toClose);
    }

    void switchTarget(String address) {
        Entry old;
        synchronized (this) {
            checkOpen();
            if (address == null || address.equals(current.address)) {
                return;
            }
            old = current;
            current = factory.apply(address);
            discardTerminated();
            retired.add(old);
            if (old.users != 0) {
                return;
            }
        }
        shutdown(old);
    }

    void cleanIdle() {
        List<Entry> expired = new ArrayList<>();
        synchronized (this) {
            if (closed) {
                return;
            }
            discardTerminated();
            long now = ticker.getAsLong();
            while (!idle.isEmpty() && now - idle.getFirst().idleSince >= idleNanos) {
                expired.add(retireOldest());
            }
        }
        expired.forEach(this::shutdown);
    }

    private Entry retireOldest() {
        Entry entry = idle.removeFirst();
        targets.remove(entry.address, entry);
        retired.add(entry);
        return entry;
    }

    private void discardTerminated() {
        retired.removeIf(entry -> entry.channel.isTerminated());
    }

    private void shutdown(Entry entry) {
        if (!entry.channel.isShutdown()) {
            entry.channel.shutdown();
        }
    }

    boolean waitForRetry(long millis) throws InterruptedException {
        return !stopRetries.await(millis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        long start = System.nanoTime();
        List<Entry> all;
        List<Entry> unused;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            all = new ArrayList<>(targets.values());
            all.add(current);
            unused = all.stream().filter(e -> e.users == 0).toList();
            all.addAll(retired);
            targets.clear();
            idle.clear();
            retired.clear();
        }

        if (cleaner != null) {
            cleaner.shutdown();
        }
        // 先同时请求关闭空闲通道。在用通道由最后一个调用者退出时关闭，允许其完成重试。
        unused.forEach(this::shutdown);
        try {
            for (Entry entry : all) {
                long remaining = shutdownNanos - (System.nanoTime() - start);
                if (remaining <= 0 || !entry.channel.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    forceShutdown(all);
                    return;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            forceShutdown(all);
        }
    }

    private void forceShutdown(List<Entry> all) {
        stopRetries.countDown();
        int forced = 0;
        for (Entry entry : all) {
            if (!entry.channel.isTerminated()) {
                entry.channel.shutdownNow();
                forced++;
            }
        }
        if (forced > 0) {
            log.warn("gRPC 客户端停止等待，已请求强制关闭 {} 条通道", forced);
        }
    }
}
