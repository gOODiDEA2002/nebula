package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.model.CancellationSignal;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 正式取消作用域回归；真实远端传输仍由各适配器验收。 */
class BoundedCallScopeTest {
    @Test
    void lateRegistrationImmediatelyCancelsAndClosedRegistrationDoesNotFire() {
        var token = new CancellationSignal();
        AtomicInteger calls = new AtomicInteger();
        var detached = token.register(calls::incrementAndGet);
        detached.close();
        token.cancel();
        var late = token.register(calls::incrementAndGet);
        token.cancel();
        late.close();
        assertThat(calls).hasValue(1);
        assertThat(token.registered()).isZero();
    }

    @Test
    void registrationAndCancellationRaceHasExactlyOneCallback() throws Exception {
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 100; i++) {
                var token = new CancellationSignal();
                AtomicInteger count = new AtomicInteger();
                CountDownLatch start = new CountDownLatch(1);
                var register = threads.submit(() -> { await(start); return token.register(count::incrementAndGet); });
                var cancel = threads.submit(() -> { await(start); token.cancel(); });
                start.countDown();
                var registration = register.get(1, TimeUnit.SECONDS);
                cancel.get(1, TimeUnit.SECONDS);
                registration.close();
                assertThat(count).hasValue(1);
                assertThat(token.registered()).isZero();
            }
        }
    }

    @Test
    void aBrokenCancellationCallbackDoesNotPreventOtherResourcesFromClosing() {
        var token = new CancellationSignal();
        AtomicInteger closed = new AtomicInteger();
        token.register(() -> { throw new IllegalStateException("CLOSE_FAILED"); });
        token.register(closed::incrementAndGet);
        token.cancel();
        assertThat(closed).hasValue(1);
        assertThat(token.callbackFailures()).isEqualTo(1);
    }

    @Test
    void preCancelledAndExpiredCallsNeverEnterTheExecutor() {
        AtomicInteger submissions = new AtomicInteger();
        var scope = new BoundedCallScope(command -> submissions.incrementAndGet(), System::nanoTime);
        var token = new CancellationSignal();
        token.cancel();
        assertThatThrownBy(() -> scope.call(token, deadline(100), call -> "unreachable"))
                .isInstanceOf(CancellationException.class);
        assertThatThrownBy(() -> scope.call(new CancellationSignal(), System.nanoTime(), call -> "unreachable"))
                .isInstanceOf(TimeoutException.class);
        assertThat(submissions).hasValue(0);
    }

    @Test
    void preInterruptedCallerCannotSubmitANewSourceCall() {
        AtomicInteger submissions = new AtomicInteger();
        var scope = new BoundedCallScope(command -> submissions.incrementAndGet(), System::nanoTime);
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> scope.call(new CancellationSignal(), deadline(1000), local -> "unreachable"))
                    .isInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(submissions).hasValue(0);
        } finally { Thread.interrupted(); }
    }

    @Test
    void cancellationInterruptsBodyAndClosesRegisteredResource() throws Exception {
        var token = new CancellationSignal();
        var entered = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var resource = new FakeResource();
        try (var workers = boundedPool(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var scope = new BoundedCallScope(workers, System::nanoTime);
            var caller = callers.submit(() -> assertThatThrownBy(() -> scope.call(token, deadline(2000), local -> {
                try (resource; var registration = local.register(resource::close)) {
                    entered.countDown();
                    new CountDownLatch(1).await();
                    return "unreachable";
                } finally { stopped.countDown(); }
            })).isInstanceOf(CancellationException.class));
            try {
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                token.cancel();
                caller.get(1, TimeUnit.SECONDS);
                assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(resource.closes).hasValue(1);
                assertThat(token.registered()).isZero();
            } finally { token.cancel(); }
        }
    }

    @Test
    void timeoutCancelsLocalBodyWithoutCancellingSiblingCalls() throws Exception {
        var token = new CancellationSignal();
        var stopped = new CountDownLatch(1);
        try (var workers = boundedPool()) {
            var scope = new BoundedCallScope(workers, System::nanoTime);
            assertThatThrownBy(() -> scope.call(token, deadline(200), local -> {
                try { new CountDownLatch(1).await(); return "unreachable"; }
                finally { stopped.countDown(); }
            })).isInstanceOf(TimeoutException.class);
            assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(token.isCancelled()).isFalse();
            assertThat(token.registered()).isZero();
        }
    }

    @Test
    void uncooperativeSourceStillOccupiesTheBoundedPoolAfterCallerTimesOut() throws Exception {
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        AtomicInteger entered = new AtomicInteger();
        var workers = boundedPool();
        try {
            var scope = new BoundedCallScope(workers, System::nanoTime);
            assertThatThrownBy(() -> scope.call(new CancellationSignal(), deadline(200), local -> {
                entered.incrementAndGet();
                try {
                    boolean done = false;
                    while (!done) {
                        try { release.await(); done = true; }
                        catch (InterruptedException ignored) { /* 只用于模拟不响应中断的来源。 */ }
                    }
                    return "late";
                } finally { exited.countDown(); }
            })).isInstanceOf(TimeoutException.class);
            assertThat(workers.getActiveCount()).isEqualTo(1);
            assertThatThrownBy(() -> scope.call(new CancellationSignal(), deadline(1000), local -> {
                entered.incrementAndGet(); return "unreachable";
            })).isInstanceOf(RejectedExecutionException.class);
            assertThat(entered).hasValue(1);
        } finally {
            release.countDown();
            workers.shutdown();
            assertThat(exited.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(workers.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void callerInterruptionIsPreservedAndPropagatesToTheWorker() throws Exception {
        var entered = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var callerThread = new AtomicReference<Thread>();
        var token = new CancellationSignal();
        try (var workers = boundedPool(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var scope = new BoundedCallScope(workers, System::nanoTime);
            var caller = callers.submit(() -> {
                callerThread.set(Thread.currentThread());
                try {
                    scope.call(token, deadline(2000), local -> {
                        try { entered.countDown(); new CountDownLatch(1).await(); return "unreachable"; }
                        finally { stopped.countDown(); }
                    });
                    return false;
                } catch (InterruptedException interrupted) {
                    return Thread.currentThread().isInterrupted();
                }
            });
            try {
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                callerThread.get().interrupt();
                assertThat(caller.get(1, TimeUnit.SECONDS)).isTrue();
                assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(token.registered()).isZero();
            } finally { token.cancel(); }
        }
    }

    @Test
    void completedFutureIsStillRejectedIfItFinishesAfterTheAbsoluteDeadline() {
        AtomicLong now = new AtomicLong(0);
        var scope = new BoundedCallScope(Runnable::run, now::get);
        var token = new CancellationSignal();
        assertThatThrownBy(() -> scope.call(token, 100, local -> { now.set(100); return "late"; }))
                .isInstanceOf(TimeoutException.class);
        assertThat(token.registered()).isZero();
    }

    private static ThreadPoolExecutor boundedPool() {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static long deadline(long millis) {
        return Math.addExact(System.nanoTime(), Duration.ofMillis(millis).toNanos());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(1, TimeUnit.SECONDS)) throw new IllegalStateException("TEST_TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static final class FakeResource implements AutoCloseable {
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger closes = new AtomicInteger();
        @Override public void close() { if (closed.compareAndSet(false, true)) closes.incrementAndGet(); }
    }

}
