package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.*;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;

/** 存储也受同一提交截止和有界资源限制；业务取消不取消保存取消终态的机会。 */
public final class BoundedRunStore implements AgentRunStore {
    private final AgentRunStore delegate;
    private final StorageCallScope calls;

    public BoundedRunStore(AgentRunStore delegate, SourceExecutionPool pool) {
        this.delegate = Objects.requireNonNull(delegate);
        calls = new StorageCallScope(pool);
    }

    @Override public BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial, AgentExecutionContext context) {
        return invoke(context, () -> delegate.begin(request, initial, context));
    }
    @Override public CommitResult commit(String runId, long revision, AgentRunSnapshot snapshot, AgentExecutionContext context) {
        return invoke(context, () -> delegate.commit(runId, revision, snapshot, context));
    }
    @Override public Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) {
        return invoke(context, () -> delegate.load(runId, context));
    }

    private <T> T invoke(AgentExecutionContext context, Callable<T> operation) {
        return calls.call(context, operation);
    }
}
