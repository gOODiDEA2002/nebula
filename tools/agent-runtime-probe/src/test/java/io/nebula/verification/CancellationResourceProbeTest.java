package io.nebula.verification;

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

/** 通用取消注册/有界资源探针；不证明远端 RPC 或 Hy3 已响应取消。 */
class CancellationResourceProbeTest {
    @Test
    void lateRegistrationImmediatelyCancelsAndClosedRegistrationDoesNotFire() {
        var token = new Cancellation();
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
                var token = new Cancellation();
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
        var token = new Cancellation();
        AtomicInteger closed = new AtomicInteger();
        token.register(() -> { throw new IllegalStateException("CLOSE_FAILED"); });
        token.register(closed::incrementAndGet);
        token.cancel();
        assertThat(closed).hasValue(1);
        assertThat(token.callbackFailures).hasValue(1);
    }

    @Test
    void preCancelledAndExpiredCallsNeverEnterTheExecutor() {
        AtomicInteger submissions = new AtomicInteger();
        var scope = new Scope(command -> submissions.incrementAndGet(), System::nanoTime);
        var token = new Cancellation();
        token.cancel();
        assertThatThrownBy(() -> scope.call(token, deadline(100), call -> "unreachable"))
                .isInstanceOf(CancellationException.class);
        assertThatThrownBy(() -> scope.call(new Cancellation(), System.nanoTime(), call -> "unreachable"))
                .isInstanceOf(TimeoutException.class);
        assertThat(submissions).hasValue(0);
    }

    @Test
    void preInterruptedCallerCannotSubmitANewSourceCall() {
        AtomicInteger submissions = new AtomicInteger();
        var scope = new Scope(command -> submissions.incrementAndGet(), System::nanoTime);
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> scope.call(new Cancellation(), deadline(1000), local -> "unreachable"))
                    .isInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(submissions).hasValue(0);
        } finally { Thread.interrupted(); }
    }

    @Test
    void cancellationInterruptsBodyAndClosesRegisteredResource() throws Exception {
        var token = new Cancellation();
        var entered = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var resource = new FakeResource();
        try (var workers = boundedPool(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var scope = new Scope(workers, System::nanoTime);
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
        var token = new Cancellation();
        var stopped = new CountDownLatch(1);
        try (var workers = boundedPool()) {
            var scope = new Scope(workers, System::nanoTime);
            assertThatThrownBy(() -> scope.call(token, deadline(200), local -> {
                try { new CountDownLatch(1).await(); return "unreachable"; }
                finally { stopped.countDown(); }
            })).isInstanceOf(TimeoutException.class);
            assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(token.cancelled).isFalse();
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
            var scope = new Scope(workers, System::nanoTime);
            assertThatThrownBy(() -> scope.call(new Cancellation(), deadline(200), local -> {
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
            assertThatThrownBy(() -> scope.call(new Cancellation(), deadline(1000), local -> {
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
        var token = new Cancellation();
        try (var workers = boundedPool(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var scope = new Scope(workers, System::nanoTime);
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
        var scope = new Scope(Runnable::run, now::get);
        var token = new Cancellation();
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

    static final class Cancellation {
        private final Set<Registration> callbacks = new LinkedHashSet<>();
        final AtomicInteger callbackFailures = new AtomicInteger();
        volatile boolean cancelled;

        Registration register(Runnable action) {
            var registration = new Registration(action);
            boolean cancelNow;
            synchronized (this) {
                cancelNow = cancelled;
                if (!cancelNow) callbacks.add(registration);
            }
            if (cancelNow) registration.fire();
            return registration;
        }

        void cancel() {
            List<Registration> active;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                active = new ArrayList<>(callbacks);
                callbacks.clear();
            }
            active.forEach(Registration::fire);
        }

        synchronized int registered() { return callbacks.size(); }

        final class Registration implements AutoCloseable {
            private final AtomicBoolean active = new AtomicBoolean(true);
            private final Runnable action;
            Registration(Runnable action) { this.action = action; }
            void fire() {
                if (!active.compareAndSet(true, false)) return;
                try { action.run(); }
                catch (RuntimeException failure) { callbackFailures.incrementAndGet(); }
            }
            @Override public void close() {
                active.set(false);
                synchronized (Cancellation.this) { callbacks.remove(this); }
            }
        }
    }

    @FunctionalInterface
    interface Call<T> { T execute(Cancellation local) throws Exception; }

    static final class Scope {
        private final Executor executor;
        private final LongSupplier clock;
        Scope(Executor executor, LongSupplier clock) { this.executor = executor; this.clock = clock; }

        <T> T call(Cancellation parent, long until, Call<T> action) throws Exception {
            check(parent, until);
            var local = new Cancellation();
            var future = new FutureTask<>(() -> { check(local, until); return action.execute(local); });
            try (var parentRegistration = parent.register(local::cancel);
                 var taskRegistration = local.register(() -> future.cancel(true))) {
                check(local, until);
                executor.execute(future);
                long remaining = until - clock.getAsLong();
                if (remaining <= 0) throw new TimeoutException();
                T result = future.get(remaining, TimeUnit.NANOSECONDS);
                check(local, until);
                return result;
            } catch (InterruptedException interrupted) {
                local.cancel();
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (ExecutionException failure) {
                local.cancel();
                if (failure.getCause() instanceof Exception exception) throw exception;
                throw failure;
            } catch (Exception failure) {
                local.cancel();
                throw failure;
            } finally {
                // 注册会先于 catch 自动解绑；此处仍直接取消 Future，防止中断留下后台任务。
                if (!future.isDone()) future.cancel(true);
            }
        }

        private void check(Cancellation token, long until) throws TimeoutException, InterruptedException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (token.cancelled) throw new CancellationException();
            if (clock.getAsLong() >= until) throw new TimeoutException();
        }
    }
}
