package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.annotation.AsyncRpc;
import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.rpc.core.context.RpcContextHolder;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 单次执行的业务尝试。仅管理器持有存储，迟到的调用无权写回结果。 */
final class AsyncRpcInvocation<T> implements Callable<T> {
    @FunctionalInterface
    interface Clock {
        long nanoTime();

        default void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    }

    private final Callable<T> business;
    private final AsyncRpc annotation;
    private final long timeoutNanos;
    private final Clock clock;
    private long started;
    private volatile long attempts;
    private volatile boolean cancelled;
    private String stopReason = "non-retryable";

    AsyncRpcInvocation(Method method, Callable<T> business, Clock clock) {
        this.clock = clock;
        this.business = business;
        annotation = method.getAnnotation(AsyncRpc.class);
        long seconds = annotation == null ? 0 : annotation.timeout();
        if (seconds < 0 || seconds > Long.MAX_VALUE / 1_000_000_000L
                || (annotation != null && annotation.maxRetries() < 0)) {
            throw new IllegalArgumentException("@AsyncRpc timeout 或 maxRetries 超出有效范围: " + method);
        }
        timeoutNanos = TimeUnit.SECONDS.toNanos(seconds);
    }

    void start() {
        started = clock.nanoTime();
    }

    boolean timed() {
        return timeoutNanos != 0;
    }

    long remainingNanos() {
        return timed() ? timeoutNanos - (clock.nanoTime() - started) : Long.MAX_VALUE;
    }

    void cancel() {
        cancelled = true;
    }

    void checkDeadline() throws TimeoutException {
        if (remainingNanos() <= 0) {
            throw new TimeoutException("异步 RPC 执行超时");
        }
    }

    private void checkActive() throws TimeoutException {
        checkDeadline();
        if (cancelled || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("异步 RPC 已中止");
        }
    }

    @Override
    public T call() throws Exception {
        if (annotation == null) {
            attempts = 1;
            return business.call();
        }
        long delayMillis = 100;
        while (true) {
            checkActive();
            attempts++;
            try {
                return RpcContextHolder.singleAttempt(this::remainingNanos, business);
            } catch (RpcNotDispatchedException failure) {
                checkActive();
                if (!annotation.retry() || attempts > annotation.maxRetries()) {
                    stopReason = annotation.retry() ? "retries-exhausted" : "retry-disabled";
                    throw failure;
                }
                if (remainingNanos() <= TimeUnit.MILLISECONDS.toNanos(delayMillis)) {
                    stopReason = "insufficient-time-for-backoff";
                    throw failure;
                }
                clock.sleep(delayMillis);
                delayMillis = Math.min(1000, delayMillis * 2);
            }
        }
    }

    AsyncRpcExecution terminal(AsyncRpcExecution source, String reason) {
        var metadata = new HashMap<>(source.getMetadata());
        metadata.put("attempts", Long.toString(attempts));
        metadata.put("stopReason", reason == null ? stopReason : reason);
        return source.toBuilder().metadata(metadata).build();
    }
}
