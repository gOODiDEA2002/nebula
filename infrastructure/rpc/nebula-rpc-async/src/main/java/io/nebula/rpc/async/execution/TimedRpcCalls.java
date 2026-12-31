package io.nebula.rpc.async.execution;

import io.nebula.rpc.core.context.RpcContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 限时调用独立于等待它的工作线程，避免线程池自阻塞和误中断 CallerRuns 的提交方。 */
final class TimedRpcCalls implements AutoCloseable {
    private final int limit;
    private final Map<AsyncRpcInvocation<?>, FutureTask<?>> active = new HashMap<>();
    private volatile boolean closed;

    TimedRpcCalls(Executor executor) {
        limit = switch (executor) {
            case ThreadPoolTaskExecutor pool -> pool.getMaxPoolSize();
            case ThreadPoolExecutor pool -> pool.getMaximumPoolSize();
            default -> 50; // 自定义执行器未暴露并发度时沿用框架默认值
        };
    }

    boolean isClosed() {
        return closed;
    }

    void checkOpen() {
        if (closed) {
            throw new RejectedExecutionException("异步 RPC 执行管理器已关闭");
        }
    }

    <T> T invoke(AsyncRpcInvocation<T> invocation) throws Exception {
        var metadata = RpcContext.getAll();
        var task = new FutureTask<>(() -> {
            try {
                RpcContext.setAll(metadata);
                return invocation.call();
            } finally {
                // 在 FutureTask 发布结果或异常前释放名额。取消不代表业务已经退出。
                release(invocation);
            }
        });
        synchronized (active) {
            checkOpen();
            if (active.size() >= limit) {
                throw new RejectedExecutionException("异步 RPC 限时调用并发名额已满");
            }
            active.put(invocation, task);
            try {
                Thread.ofVirtual().name("async-rpc-call").start(() -> {
                    try {
                        task.run();
                    } finally {
                        // 启动前被取消时，任务体不会执行。
                        if (task.isCancelled()) {
                            release(invocation);
                        }
                    }
                });
            } catch (RuntimeException | Error failure) {
                active.remove(invocation);
                throw failure;
            }
        }
        try {
            return task.get(invocation.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException e) {
            invocation.cancel();
            task.cancel(true);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            if (e.getCause() instanceof Exception failure) {
                throw failure;
            }
            throw e;
        }
    }

    private void release(AsyncRpcInvocation<?> invocation) {
        synchronized (active) {
            active.remove(invocation);
        }
    }

    @Override
    public void close() {
        Map<AsyncRpcInvocation<?>, FutureTask<?>> pending;
        synchronized (active) {
            closed = true;
            pending = Map.copyOf(active);
        }
        pending.forEach((invocation, task) -> {
            invocation.cancel();
            task.cancel(true);
        });
    }
}
