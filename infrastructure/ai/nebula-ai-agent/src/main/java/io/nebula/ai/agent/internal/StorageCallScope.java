package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.CancellationSignal;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/** 运行提交与恢复提交共用的有界存储调用，不受已结束的业务取消信号支配。 */
public final class StorageCallScope {
    private final BoundedCallScope calls;
    public StorageCallScope(SourceExecutionPool pool) { calls = new BoundedCallScope(Objects.requireNonNull(pool), System::nanoTime); }
    public <T> T call(AgentExecutionContext context, Callable<T> operation) {
        context.budget().requireCommitTime();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(context.budget().remainingCommitMillis());
        try {
            T result = calls.call(new CancellationSignal(), deadline, local -> operation.call());
            context.budget().requireCommitTime();
            return result;
        } catch (RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new IllegalStateException("STORE_CALL_UNCONFIRMED", failure); }
    }
}
