package io.nebula.rpc.grpc.client;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.nebula.rpc.grpc.config.GrpcRpcProperties.ClientConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GrpcChannelPoolTest {
    private final ClientConfig config = new ClientConfig();
    private final AtomicLong clock = new AtomicLong();

    @Test
    void defaultsAndValidationApplyBeforeOpeningAnyChannel() {
        assertThat(config.getTargetIdleTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(config.getTargetCleanupInterval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.getMaxIdleTargets()).isEqualTo(256);
        assertThat(config.getShutdownTimeout()).isEqualTo(Duration.ofSeconds(5));
        config.setTargetCleanupInterval(Duration.ZERO);
        assertThatThrownBy(this::pool).isInstanceOf(IllegalArgumentException.class);
        config.setTargetCleanupInterval(Duration.ofSeconds(1));
        config.setMaxIdleTargets(-1);
        assertThatThrownBy(this::pool).isInstanceOf(IllegalArgumentException.class);
        config.setMaxIdleTargets(0);
        config.setTargetIdleTimeout(Duration.ofSeconds(-1));
        assertThatThrownBy(this::pool).isInstanceOf(IllegalArgumentException.class);
        config.setTargetIdleTimeout(Duration.ZERO);
        config.setShutdownTimeout(Duration.ofMillis(-1));
        assertThatThrownBy(this::pool).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void bindsClientConfigurationFromPropertyNames() {
        var source = new MapConfigurationPropertySource(Map.of(
                "nebula.rpc.grpc.client.target-idle-timeout", "2m",
                "nebula.rpc.grpc.client.target-cleanup-interval", "3s",
                "nebula.rpc.grpc.client.max-idle-targets", "64",
                "nebula.rpc.grpc.client.shutdown-timeout", "500ms"));
        var bound = new Binder(source).bind("nebula.rpc.grpc.client", ClientConfig.class).get();
        assertThat(bound.getTargetIdleTimeout()).isEqualTo(Duration.ofMinutes(2));
        assertThat(bound.getTargetCleanupInterval()).isEqualTo(Duration.ofSeconds(3));
        assertThat(bound.getMaxIdleTargets()).isEqualTo(64);
        assertThat(bound.getShutdownTimeout()).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void idleClockStartsAtLastReleaseAndEvictionUsesReleaseOrder() {
        config.setMaxIdleTargets(2);
        config.setTargetIdleTimeout(Duration.ofNanos(10));
        try (var pool = pool()) {
            var a = pool.acquireTarget("a");
            var b = pool.acquireTarget("b");
            var c = pool.acquireTarget("c");
            var secondA = pool.acquireTarget("a");
            assertThat(secondA).isSameAs(a);
            pool.release(a);
            clock.set(100);
            pool.cleanIdle();
            assertThat(a.channel.isShutdown()).isFalse();
            pool.release(b);
            pool.release(c);
            pool.release(pool.acquireTarget("b"));
            pool.release(secondA);
            assertThat(c.channel.isShutdown()).isTrue();
            assertThat(b.channel.isShutdown()).isFalse();

            clock.set(109);
            pool.cleanIdle();
            assertThat(a.channel.isShutdown()).isFalse();
            pool.release(pool.acquireTarget("b"));
            clock.set(110);
            pool.cleanIdle();
            assertThat(a.channel.isShutdown()).isTrue();
            assertThat(b.channel.isShutdown()).isFalse();
            var replacement = pool.acquireTarget("a");
            assertThat(replacement).isNotSameAs(a);
            pool.release(replacement);
        }
    }

    @Test
    void retirementDoesNotHoldLockOrCloseARecreatedAddress() throws Exception {
        config.setTargetIdleTimeout(Duration.ZERO);
        var proceed = new CountDownLatch(1);
        try (var pool = pool(); var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var original = pool.acquireTarget("node");
            var old = (TestChannel) original.channel;
            old.shutdownGate = proceed;
            pool.release(original);
            var cleanup = tasks.submit(pool::cleanIdle);
            try {
                assertThat(old.shuttingDown.await(2, TimeUnit.SECONDS)).isTrue();
                var next = tasks.submit(() -> pool.acquireTarget("node")).get(2, TimeUnit.SECONDS);
                proceed.countDown();
                cleanup.get(2, TimeUnit.SECONDS);
                assertThat(next).isNotSameAs(original);
                assertThat(next.channel.isShutdown()).isFalse();
                pool.release(next);
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test
    void cleanerStartsLazilyAndExitsOnClose() throws Exception {
        config.setTargetCleanupInterval(Duration.ofMillis(10));
        config.setTargetIdleTimeout(Duration.ZERO);
        var worker = new AtomicReference<Thread>();
        var caller = Thread.currentThread();
        try (var pool = new GrpcChannelPool(config, () -> {
            if (Thread.currentThread() != caller) {
                worker.set(Thread.currentThread());
            }
            return clock.get();
        }, name -> entry(name, new TestChannel()))) {
            pool.release(pool.acquireDefault());
            assertThat(worker.get()).isNull();
            var target = pool.acquireTarget("dynamic");
            pool.release(target);
            assertThat(target.channel.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(worker.get()).isNotNull();
        assertThat(worker.get().join(Duration.ofSeconds(2))).isTrue();
    }

    @Test
    void failedReplacementPreservesCurrentChannelAndZeroIdleLimitDisablesReuse() {
        config.setMaxIdleTargets(0);
        try (var pool = new GrpcChannelPool(config, clock::get, name -> {
            if ("bad".equals(name)) {
                throw new IllegalArgumentException("bad");
            }
            return entry(name, new TestChannel());
        })) {
            var current = pool.acquireDefault();
            pool.release(current);
            assertThatThrownBy(() -> pool.switchTarget("bad")).isInstanceOf(IllegalArgumentException.class);
            var after = pool.acquireDefault();
            assertThat(after).isSameAs(current);
            assertThat(current.channel.isShutdown()).isFalse();
            pool.release(after);
            var target = pool.acquireTarget("short-lived");
            pool.release(target);
            assertThat(target.channel.isShutdown()).isTrue();
        }
    }

    @Test
    void allChannelsIncludingReplacedAndBusyOnesShareOneShutdownDeadline() {
        config.setShutdownTimeout(Duration.ofMillis(150));
        List<TestChannel> channels = new ArrayList<>();
        var pool = new GrpcChannelPool(config, clock::get, name -> {
            var channel = new TestChannel();
            channel.stall = true;
            channels.add(channel);
            return entry(name, channel);
        });
        pool.switchTarget("second");
        var oldInUse = pool.acquireDefault();
        pool.switchTarget("third");
        for (int i = 0; i < 10; i++) {
            pool.release(pool.acquireTarget("node-" + i));
        }
        var busy = pool.acquireTarget("busy");
        long start = System.nanoTime();
        pool.close();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsedMillis).isBetween(100L, 1500L);
        assertThat(channels).hasSize(14).allMatch(channel -> channel.forced);
        assertThat(channels.stream().filter(c -> c.waiting.getCount() == 0)).hasSize(1);
        assertThat(channels.stream().filter(c -> c.shuttingDown.getCount() == 0)).hasSize(12);
        pool.release(oldInUse);
        pool.release(busy);
        pool.close();
    }

    @Test
    void interruptAbortsWaitForAllChannelsAndPreservesInterruptStatus() throws Exception {
        var channel = new TestChannel();
        channel.stall = true;
        var pool = new GrpcChannelPool(config, clock::get, name -> entry(name, channel));
        var interrupted = new AtomicReference<Boolean>();
        var thread = Thread.ofVirtual().start(() -> {
            pool.close();
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        assertThat(channel.waiting.await(2, TimeUnit.SECONDS)).isTrue();
        thread.interrupt();
        assertThat(thread.join(Duration.ofSeconds(2))).isTrue();
        assertThat(interrupted.get()).isTrue();
        assertThat(channel.forced).isTrue();
    }

    private GrpcChannelPool pool() {
        return new GrpcChannelPool(config, clock::get, name -> entry(name, new TestChannel()));
    }

    private static GrpcChannelPool.Entry entry(String name, TestChannel channel) {
        return new GrpcChannelPool.Entry(name, channel, null);
    }

    /** 独立控制发起关闭、终止和强制关闭，避免依赖网络超时。 */
    private static final class TestChannel extends ManagedChannel {
        final CountDownLatch shuttingDown = new CountDownLatch(1);
        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch terminated = new CountDownLatch(1);
        CountDownLatch shutdownGate = new CountDownLatch(0);
        boolean stall;
        volatile boolean forced;

        @Override
        public ManagedChannel shutdown() {
            shuttingDown.countDown();
            try {
                shutdownGate.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (!stall) {
                terminated.countDown();
            }
            return this;
        }

        @Override
        public boolean isShutdown() {
            return forced || shuttingDown.getCount() == 0;
        }

        @Override
        public boolean isTerminated() {
            return terminated.getCount() == 0;
        }

        @Override
        public ManagedChannel shutdownNow() {
            forced = true;
            terminated.countDown();
            return this;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            waiting.countDown();
            return terminated.await(timeout, unit);
        }

        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(MethodDescriptor<ReqT, RespT> method, CallOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String authority() {
            return "test";
        }
    }
}
