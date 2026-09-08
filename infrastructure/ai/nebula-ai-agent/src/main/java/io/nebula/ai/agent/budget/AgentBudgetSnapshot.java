package io.nebula.ai.agent.budget;



import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 已提交预算计数；不把崩溃窗口内未确认的尝试解释为零成本。 */
public record AgentBudgetSnapshot(ExecutionBudget.Limits limits, ExecutionBudget.Deadlines deadlines,
                     ExecutionBudget.Snapshot counters, int proposalRepairs, int maxProposalRepairs) {
    public AgentBudgetSnapshot {
        if (limits == null || deadlines == null || counters == null || maxProposalRepairs < 0
                || proposalRepairs < 0 || proposalRepairs > maxProposalRepairs) throw invalid("BUDGET");
        var c = counters;
        if (c.models() < 0 || c.tools() < 0 || c.remote() < 0 || c.reservedModels() < 0 || c.reservedRemote() < 0
                || c.chargedTokens() < 0 || c.reservedTokens() < 0 || c.estimatedAttempts() < 0
                || c.estimatedAttempts() > c.models() || c.tools() > limits.tools()
                || (long) c.models() + c.reservedModels() + (c.finalReserved() ? 1 : 0) > limits.models()
                || (long) c.remote() + c.reservedRemote() > limits.remote()) throw invalid("BUDGET");
        if (c.stopReason() != null) id(c.stopReason());
        if (!"TOKEN_BOUND_VIOLATION".equals(c.stopReason())) {
            long available = limits.tokens() - c.chargedTokens();
            if (available < 0 || c.reservedTokens() > available
                    || (c.finalReserved() && limits.finalTokens() > available - c.reservedTokens())) throw invalid("BUDGET");
        }
    }
}
