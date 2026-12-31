package io.nebula.ai.agent.context;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.Objects;

/** 显式有界来源池；忽略中断的来源继续占用槽位，不通过新增线程绕过上限。 */
public final class SourceExecutionPool implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final Set<Runnable> submitted = ConcurrentHashMap.newKeySet();

    public SourceExecutionPool(int concurrency, int queueCapacity) {
        if (concurrency < 1 || concurrency > 256 || queueCapacity < 0 || queueCapacity > 65_536) {
            throw new IllegalArgumentException("INVALID_SOURCE_POOL_LIMITS");
        }
        BlockingQueue<Runnable> queue = queueCapacity == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(queueCapacity);
        executor = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.MILLISECONDS, queue,
                Thread.ofVirtual().name("agent-source-", 0).factory(), new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            protected void afterExecute(Runnable task, Throwable failure) {
                submitted.remove(task);
            }
        };
    }

    static SourceExecutionPool ledger(int concurrency, int queueCapacity) {
        var pool = new SourceExecutionPool(concurrency, queueCapacity);
        // 手工构造的执行器也只在有账本任务时保留工作线程。
        pool.executor.setKeepAliveTime(1, TimeUnit.SECONDS);
        pool.executor.allowCoreThreadTimeOut(true);
        return pool;
    }

    public synchronized void execute(Runnable action) {
        Objects.requireNonNull(action);
        submitted.add(action);
        try {
            executor.execute(action);
        } catch (RuntimeException failure) {
            submitted.remove(action);
            throw failure;
        }
    }

    public void discard(Runnable task) {
        if (executor.remove(task)) submitted.remove(task);
    }
    public int active() { return executor.getActiveCount(); }
    public int queued() { return executor.getQueue().size(); }
    public boolean isShutdown() { return executor.isShutdown(); }

    /** 不无限等待不响应取消的远端代码；应用关闭流程可另行有界观察。 */
    @Override
    public synchronized void close() {
        executor.shutdownNow();
        for (Runnable task : submitted) {
            if (task instanceof Future<?> future) future.cancel(true);
        }
        submitted.clear();
    }
}
