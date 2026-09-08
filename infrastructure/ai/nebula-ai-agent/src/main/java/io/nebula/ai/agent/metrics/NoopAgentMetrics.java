package io.nebula.ai.agent.metrics;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;

/** 缺 Micrometer 或应用未提供注册表时的空实现；不缓存任何参数。 */
public final class NoopAgentMetrics implements AgentMetrics {
    public static final NoopAgentMetrics INSTANCE = new NoopAgentMetrics();

    @Override public void recordRun(String status, boolean reused, long durationNanos) { }
    @Override public void recordModelAttempt(ExecutionBudget.Purpose purpose, ExecutionBudget.Settlement settlement, long durationNanos) { }
    @Override public void recordToolCall(String status, String errorCode, boolean dispatched, long durationNanos) { }
    @Override public void recordSourceFailure(String status) { }
    @Override public void recordCommit(String outcome, long durationNanos) { }
    @Override public void recordBudgetRejection(Stage stage, String code) { }
    @Override public void recordPoolRejection(PoolRole role) { }
    @Override public void recordLedgerSettleFailure() { }
    @Override public void recordRecovery(String outcome, boolean expiredUnfinalized, long durationNanos) { }
    @Override public AutoCloseable registerPool(PoolRole role, SourceExecutionPool pool) { return () -> { }; }
}
