package io.nebula.ai.agent.context;

import io.nebula.ai.agent.internal.BoundedCallScope;
import io.nebula.ai.agent.model.CancellationSignal;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class SourceExecutionPoolTest {
    @Test
    void closingPoolCancelsBothRunningAndQueuedFuturesWithoutWaitingForUncooperativeBody() throws Exception {
        var release = new CountDownLatch(1); var entered = new CountDownLatch(1); var exited = new CountDownLatch(1);
        AtomicInteger queuedExecutions = new AtomicInteger();
        try (var pool = new SourceExecutionPool(1, 1)) {
            var running = new FutureTask<>(() -> {
                entered.countDown();
                try {
                    while (release.getCount() > 0) {
                        try { release.await(); } catch (InterruptedException ignored) { }
                    }
                    return "late";
                } finally { exited.countDown(); }
            });
            var queued = new FutureTask<>(queuedExecutions::incrementAndGet);
            try {
                pool.execute(running);
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                pool.execute(queued);
                assertThat(pool.queued()).isEqualTo(1);
                pool.close();
                assertThat(running.isCancelled()).isTrue();
                assertThat(queued.isCancelled()).isTrue();
                assertThat(queuedExecutions).hasValue(0);
                assertThat(pool.isShutdown()).isTrue();
                assertThatThrownBy(() -> pool.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
            } finally {
                release.countDown();
                assertThat(exited.await(1, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void timedOutQueuedCallDoesNotLeaveATombstoneInTheBoundedQueue() throws Exception {
        var release = new CountDownLatch(1); var entered = new CountDownLatch(1);
        try (var pool = new SourceExecutionPool(1, 1)) {
            pool.execute(() -> {
                entered.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            try {
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                var scope = new BoundedCallScope(pool, System::nanoTime);
                assertThatThrownBy(() -> scope.call(new CancellationSignal(), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
                        local -> "must-not-run")).isInstanceOf(TimeoutException.class);
                assertThat(pool.queued()).isZero();
                var next = new FutureTask<>(() -> "next");
                pool.execute(next); release.countDown();
                assertThat(next.get(1, TimeUnit.SECONDS)).isEqualTo("next");
            } finally { release.countDown(); }
        }
    }

    @Test
    void poolLimitsAreExplicitAndBounded() {
        assertThatThrownBy(() -> new SourceExecutionPool(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SourceExecutionPool(257, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SourceExecutionPool(1, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SourceExecutionPool(1, 65537)).isInstanceOf(IllegalArgumentException.class);
    }
}
