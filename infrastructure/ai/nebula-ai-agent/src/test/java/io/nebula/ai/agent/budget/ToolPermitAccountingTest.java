package io.nebula.ai.agent.budget;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class ToolPermitAccountingTest {
    private static ExecutionBudget budget() {
        return new ExecutionBudget(new ExecutionBudget.Limits(8, 8, 8, 1000, 100),
                new ExecutionBudget.Deadlines(100, 150, 200, 1), () -> 0);
    }

    @Test
    void interleavedCallsKeepPerInvocationCostsInTheSameLedger() {
        var budget = budget();
        try (var first = budget.tool(new ExecutionBudget.Cost(2, 1, 100));
             var second = budget.tool(new ExecutionBudget.Cost(1, 1, 150))) {
            first.remoteAttempt(); second.remoteAttempt(); first.remoteAttempt();
            try (var a = first.model(100); var b = second.model(150)) {
                b.start(); a.start();
                a.settle(new ExecutionBudget.Usage(20L, 10L, 30L));
                b.settle(new ExecutionBudget.Usage(30L, 20L, 50L));
            }
            assertThat(first.usage()).isEqualTo(new ExecutionBudget.AttemptUsage(2, 1, 30, 0));
            assertThat(second.usage()).isEqualTo(new ExecutionBudget.AttemptUsage(1, 1, 50, 0));
            assertThat(budget.snapshot().chargedTokens()).isEqualTo(80);
        }
        assertThat(budget.snapshot().reservedTokens()).isZero();
    }

    @Test
    void abortingToolSettlesStartedChildrenAndReleasesUnsentChildrenExactlyOnce() {
        var budget = budget();
        var tool = budget.tool(new ExecutionBudget.Cost(1, 3, 300));
        var sent = tool.model(100);
        var unsent = tool.model(100);
        sent.start();
        tool.close();
        tool.abort();
        assertThat(tool.usage()).isEqualTo(new ExecutionBudget.AttemptUsage(0, 1, 100, 1));
        assertThat(budget.snapshot().reservedModels()).isZero();
        assertThat(budget.snapshot().reservedRemote()).isZero();
        assertThat(budget.snapshot().reservedTokens()).isZero();
        assertThatThrownBy(unsent::start).hasMessage("PERMIT_STATE");
        assertThat(sent.settle(new ExecutionBudget.Usage(1L, 1L, 2L)).accepted()).as("迟到收据不改写已保守结清的子调用").isFalse();
        assertThat(tool.usage()).isEqualTo(new ExecutionBudget.AttemptUsage(0, 1, 100, 1));
        sent.close(); unsent.close(); tool.abort(); tool.close();
        assertThat(tool.usage().chargedTokens()).isEqualTo(100);
    }

    @Test
    void rejectedProposalStillConsumesOnlyOneInvocationAndZeroRemoteBudget() {
        var budget = budget();
        try (var proposal = budget.proposal()) {
            assertThatThrownBy(proposal::remoteAttempt).hasMessage("PERMIT_NOT_PLANNED");
            assertThatThrownBy(() -> proposal.model(10)).hasMessage("PERMIT_NOT_PLANNED");
        }
        assertThat(budget.snapshot().tools()).isEqualTo(1);
        assertThat(budget.snapshot().remote()).isZero();
        assertThat(budget.snapshot().models()).isZero();
    }

    @Test
    void validProposalCanFixItsCostPlanOnlyOnceWithoutCountingTwice() {
        var budget = budget();
        try (var proposal = budget.proposal()) {
            proposal.plan(new ExecutionBudget.Cost(1, 0, 0));
            assertThatThrownBy(() -> proposal.plan(new ExecutionBudget.Cost(2, 0, 0))).hasMessage("PERMIT_ALREADY_PLANNED");
            proposal.remoteAttempt();
            assertThat(proposal.usage().remoteRequests()).isEqualTo(1);
        }
        assertThat(budget.snapshot().tools()).isEqualTo(1);
        assertThat(budget.snapshot().reservedRemote()).isZero();
    }

    @Test
    void failedPlanDoesNotReserveResourcesOrSpendTheFinalizationReserve() {
        var budget = budget();
        try (var proposal = budget.proposal()) {
            assertThatThrownBy(() -> proposal.plan(new ExecutionBudget.Cost(1, 8, 900))).hasMessage("MODEL_LIMIT");
        }
        assertThat(budget.snapshot().tools()).isEqualTo(1);
        assertThat(budget.snapshot().reservedModels()).isZero();
        assertThat(budget.snapshot().reservedTokens()).isZero();
        assertThat(budget.snapshot().finalReserved()).isTrue();
    }
}
