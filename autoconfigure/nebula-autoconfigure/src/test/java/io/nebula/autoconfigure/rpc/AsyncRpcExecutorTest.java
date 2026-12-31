package io.nebula.autoconfigure.rpc;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AsyncRpcExecutorTest {

    @Test
    void shutdownDrainsAcceptedTasksAndRejectsNewOnes() throws Exception {
        var config = new AsyncRpcProperties();
        config.getExecutor().setCorePoolSize(1);
        config.getExecutor().setMaxPoolSize(1);
        config.getExecutor().setQueueCapacity(1);
        var executor = (ThreadPoolTaskExecutor) new AsyncRpcAutoConfiguration().asyncRpcExecutor(config);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            executor.execute(completed::countDown);
            var shutdown = Thread.ofPlatform().start(executor::shutdown);
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> executor.getThreadPoolExecutor().isShutdown());
            assertThatThrownBy(() -> executor.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
            release.countDown();
            shutdown.join(5000);
            assertThat(shutdown.isAlive()).isFalse();
            assertThat(completed.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void saturatedPoolRunsInlineAndClosedPoolRejects() throws Exception {
        var config = new AsyncRpcProperties();
        config.getExecutor().setCorePoolSize(1);
        config.getExecutor().setMaxPoolSize(1);
        config.getExecutor().setQueueCapacity(0);
        var executor = (ThreadPoolTaskExecutor) new AsyncRpcAutoConfiguration().asyncRpcExecutor(config);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var thread = new AtomicReference<Thread>();
            executor.execute(() -> thread.set(Thread.currentThread()));
            assertThat(thread.get()).isSameAs(Thread.currentThread());
        } finally {
            release.countDown();
            executor.shutdown();
        }
        assertThatThrownBy(() -> executor.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
    }
}
