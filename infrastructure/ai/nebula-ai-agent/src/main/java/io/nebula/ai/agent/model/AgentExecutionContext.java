package io.nebula.ai.agent.model;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CancellationException;

import static io.nebula.ai.agent.internal.ProtocolValues.id;

/** 服务端创建的执行上下文；不得序列化或从模型参数还原。 */
public final class AgentExecutionContext implements AutoCloseable {
    private final ToolCatalogSnapshot.Identity identity;
    private final ExecutionBudget budget;
    private final CancellationSignal cancellation;
    private final Clock clock;
    private final String traceId;
    private final ExecutionBudget.ToolPermit toolPermit;
    private final CancellationSignal.Registration budgetCancellation;
    private final ExecutionBudget.ModelPermit modelPermit;
    private final ExecutionBudget.Purpose purpose;
    private final String executionId;

    public AgentExecutionContext(ToolCatalogSnapshot.Identity identity, ExecutionBudget budget,
                                 CancellationSignal cancellation, Clock clock, String traceId) {
        this(identity, budget, cancellation, clock, traceId, null, true);
    }

    private AgentExecutionContext(ToolCatalogSnapshot.Identity identity, ExecutionBudget budget,
                                  CancellationSignal cancellation, Clock clock, String traceId,
                                  ExecutionBudget.ToolPermit toolPermit, boolean root) {
        this(identity, budget, cancellation, clock, traceId, toolPermit, root, null, ExecutionBudget.Purpose.EXECUTION,
                java.util.UUID.randomUUID().toString());
    }

    private AgentExecutionContext(ToolCatalogSnapshot.Identity identity, ExecutionBudget budget,
                                  CancellationSignal cancellation, Clock clock, String traceId,
                                  ExecutionBudget.ToolPermit toolPermit, boolean root,
                                  ExecutionBudget.ModelPermit modelPermit, ExecutionBudget.Purpose purpose, String executionId) {
        this.identity = Objects.requireNonNull(identity);
        this.budget = Objects.requireNonNull(budget);
        this.cancellation = Objects.requireNonNull(cancellation);
        this.clock = Objects.requireNonNull(clock);
        id(traceId);
        this.traceId = traceId;
        this.toolPermit = toolPermit;
        this.budgetCancellation = root ? cancellation.register(budget::cancel) : null;
        this.modelPermit = modelPermit;
        this.purpose = Objects.requireNonNull(purpose);
        this.executionId = executionId;
    }

    public ToolCatalogSnapshot.Identity identity() { return identity; }
    public ExecutionBudget budget() { return budget; }
    public CancellationSignal cancellation() { return cancellation; }
    public Instant now() { return clock.instant(); }
    public String traceId() { return traceId; }
    /** 同一执行及子调用共享的租约所有者标识；不是用户授权凭证，不进入快照或模型参数。 */
    public String executionId() { return executionId; }

    public AgentExecutionContext forTool(ExecutionBudget.ToolPermit permit, CancellationSignal localCancellation) {
        if (!budget.owns(permit)) throw new IllegalArgumentException("TOOL_BUDGET_MISMATCH");
        return new AgentExecutionContext(identity, budget, localCancellation, clock, traceId, Objects.requireNonNull(permit), false,
                null, ExecutionBudget.Purpose.EXECUTION, executionId);
    }

    public ExecutionBudget.ToolPermit toolPermit() {
        if (toolPermit == null) throw new IllegalStateException("TOOL_PERMIT_REQUIRED");
        return toolPermit;
    }

    public boolean hasToolPermit() { return toolPermit != null; }

    public AgentExecutionContext forModel(ExecutionBudget.ModelPermit permit, CancellationSignal localCancellation) {
        if (!budget.owns(permit)) throw new IllegalArgumentException("MODEL_BUDGET_MISMATCH");
        return new AgentExecutionContext(identity, budget, localCancellation, clock, traceId, toolPermit, false, permit, permit.purpose(), executionId);
    }

    public ExecutionBudget.ModelPermit modelPermit() {
        if (modelPermit == null) throw new IllegalStateException("MODEL_PERMIT_REQUIRED");
        return modelPermit;
    }

    public void requireActive() {
        if (cancellation.isCancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        budget.requireCurrentResult(purpose);
    }

    @Override
    public void close() {
        if (budgetCancellation != null) budgetCancellation.close();
    }
}
