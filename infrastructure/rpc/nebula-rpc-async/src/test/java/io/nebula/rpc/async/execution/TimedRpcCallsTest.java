package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.annotation.AsyncRpc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TimedRpcCallsTest {
    interface Service {
        @AsyncRpc(timeout = 10) int run();
    }

    @Test
    void cancelledBeforeBusinessReleasesTheOnlySlot() throws Exception {
        var method = Service.class.getMethod("run");
        try (var pool = Executors.newFixedThreadPool(1); var calls = new TimedRpcCalls(pool)) {
            var cancelled = new AsyncRpcInvocation<>(method, () -> {
                throw new AssertionError("已取消的调用进入了业务");
            }, System::nanoTime);
            cancelled.start();
            cancelled.cancel();
            assertThatThrownBy(() -> calls.invoke(cancelled)).isInstanceOf(CancellationException.class);
            var next = new AsyncRpcInvocation<>(method, () -> 2, System::nanoTime);
            next.start();
            assertThat(calls.invoke(next)).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void slotMustBeReleasedBeforePublishingOutcome(boolean fail) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        var method = Service.class.getMethod("run");
        try (var pool = Executors.newFixedThreadPool(1); var calls = new TimedRpcCalls(pool)) {
            var invocation = new AsyncRpcInvocation<>(method, () -> {
                worker.set(Thread.currentThread());
                entered.countDown();
                release.await();
                if (fail) throw new IllegalStateException("业务失败");
                return 1;
            }, System::nanoTime);
            var field = TimedRpcCalls.class.getDeclaredField("active");
            field.setAccessible(true);
            var active = (Map<?, ?>) field.get(calls);
            invocation.start();
            var caller = pool.submit(() -> calls.invoke(invocation));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                // 固定业务返回与释放名额之间的窗口，直接观察等待方拿到的 Future。
                synchronized (active) {
                    var future = Stream.concat(active.keySet().stream(), active.values().stream())
                            .filter(Future.class::isInstance).map(Future.class::cast).findFirst().orElseThrow();
                    release.countDown();
                    await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(3, TimeUnit.SECONDS)
                            .until(() -> worker.get().getState() == Thread.State.BLOCKED);
                    assertThat(future.isDone()).isFalse();
                }
            } finally {
                release.countDown();
            }
            if (fail) {
                assertThatThrownBy(() -> caller.get(3, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IllegalStateException.class);
            } else {
                assertThat(caller.get(3, TimeUnit.SECONDS)).isOne();
            }
            synchronized (active) {
                assertThat(active).isEmpty();
            }
            var next = new AsyncRpcInvocation<>(method, () -> 2, System::nanoTime);
            next.start();
            assertThat(calls.invoke(next)).isEqualTo(2);
        }
    }
}
