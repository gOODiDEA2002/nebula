package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.internal.BoundedCallScope;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.CancellationSignal;
import io.nebula.ai.rag.evidence.RagCallScope;
import io.nebula.ai.rag.evidence.RagCancellation;
import io.nebula.ai.rag.evidence.RagExecutionContext;
import io.nebula.ai.rag.evidence.RagResultLimits;
import io.nebula.ai.rag.evidence.RagScope;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** 可选 Agent/RAG 桥接；重用 ToolPermit 和有界资源，不复制预算或接管资源所有权。 */
public final class AgentRagExecutionContexts {
    private AgentRagExecutionContexts() { }

    /** ragPool 必须独立于正在同步等待本次工具的外层池；由应用负责关闭。 */
    public static RagExecutionContext create(AgentExecutionContext context, List<RagScope.Constraint> requiredScope,
                                             RagResultLimits limits, SourceExecutionPool ragPool) {
        Objects.requireNonNull(context).requireActive();
        ExecutionBudget.ToolPermit permit = context.toolPermit();
        var scope = new BoundedCallScope(Objects.requireNonNull(ragPool), System::nanoTime);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                context.budget().remainingMillis(ExecutionBudget.Purpose.EXECUTION));
        RagCallScope resources = new RagCallScope() {
            @Override
            public <T> T call(RagCancellation parent, long until, Call<T> action) throws Exception {
                var cancellation = new CancellationSignal();
                try (var registration = parent.onCancel(cancellation::cancel)) {
                    return scope.call(cancellation, until, local -> action.execute(adapt(local)));
                }
            }
        };
        return new RagExecutionContext(deadline, System::nanoTime, adapt(context.cancellation()), resources,
                requiredScope, () -> { context.requireActive(); permit.remoteAttempt(); }, limits);
    }

    private static RagCancellation adapt(CancellationSignal signal) {
        return new RagCancellation() {
            @Override public boolean isCancelled() { return signal.isCancelled(); }
            @Override public Registration onCancel(Runnable action) {
                var registration = signal.register(action);
                return registration::close;
            }
        };
    }
}
