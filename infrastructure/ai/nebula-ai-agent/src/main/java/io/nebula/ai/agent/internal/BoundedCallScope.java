package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.CancellationSignal;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/** 单次调用的局部取消域；超时不会取消同一运行的其他工具。 */
public final class BoundedCallScope {
    private final Executor executor;
    private final LongSupplier clock;
    private final java.util.function.Consumer<Runnable> discard;

    public BoundedCallScope(SourceExecutionPool pool, LongSupplier nanoClock) {
        this(Objects.requireNonNull(pool)::execute, nanoClock, pool::discard);
    }

    BoundedCallScope(Executor executor, LongSupplier nanoClock) {
        this(executor, nanoClock, ignored -> { });
    }

    private BoundedCallScope(Executor executor, LongSupplier nanoClock, java.util.function.Consumer<Runnable> discard) {
        this.executor = Objects.requireNonNull(executor);
        this.clock = Objects.requireNonNull(nanoClock);
        this.discard = discard;
    }

    @FunctionalInterface
    public interface Call<T> { T execute(CancellationSignal local) throws Exception; }

    public <T> T call(CancellationSignal parent, long until, Call<T> action) throws Exception {
        check(parent, until);
        var local = new CancellationSignal();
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
            if (!future.isDone()) future.cancel(true);
            if (future.isCancelled()) discard.accept(future);
        }
    }

    private void check(CancellationSignal token, long until) throws TimeoutException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (token.isCancelled()) throw new CancellationException();
        if (clock.getAsLong() >= until) throw new TimeoutException();
    }
}
