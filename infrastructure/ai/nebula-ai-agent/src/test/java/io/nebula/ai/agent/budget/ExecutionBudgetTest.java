package io.nebula.ai.agent.budget;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static io.nebula.ai.agent.budget.ExecutionBudget.Purpose.EXECUTION;
import static io.nebula.ai.agent.budget.ExecutionBudget.Purpose.FINALIZATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 账本测试不包含实际模型传输、RPC 或生产费用；用于验证共同调用契约。 */
class ExecutionBudgetTest {
    @Test
    void missingPurposeCannotBorrowTheLaterFinalizationDeadline() {
        var budget = budget(8, 8, 8, 100, new AtomicLong(110));
        var before = budget.snapshot();
        assertThatThrownBy(() -> budget.model(null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> budget.remainingMillis(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> budget.requireCurrentResult(null)).isInstanceOf(NullPointerException.class);
        assertThat(budget.snapshot()).isEqualTo(before);
        assertThatThrownBy(() -> budget.model(EXECUTION, 1)).hasMessage("DEADLINE");
    }

    static ExecutionBudget budget(int models, int tools, int remote, long tokens, AtomicLong now) {
        return new ExecutionBudget(new ExecutionBudget.Limits(models, tools, remote, tokens, 20),
                new ExecutionBudget.Deadlines(100, 130, 150, 5), now::get);
    }

    @Test
    void finalModelAndTokensCannotBeSpentByEvidenceCollection() {
        var b = budget(2, 2, 2, 50, new AtomicLong());
        try (var call = b.model(EXECUTION, 30)) {
            call.start();
            call.settle(new ExecutionBudget.Usage(20L, 10L, 30L));
        }
        assertThatThrownBy(() -> b.model(EXECUTION, 1)).hasMessage("MODEL_LIMIT");
        try (var call = b.model(FINALIZATION, 20)) {
            call.start();
            call.settle(new ExecutionBudget.Usage(10L, 5L, 15L));
        }
        assertThat(b.snapshot().models()).isEqualTo(2);
        assertThat(b.snapshot().chargedTokens()).isEqualTo(45);
        assertThat(b.snapshot().reservedTokens()).isZero();
    }

    @Test
    void tokenReserveProtectsFinalizationEvenWithSpareModelCalls() {
        var b = budget(8, 8, 8, 50, new AtomicLong());
        var first = b.model(EXECUTION, 30);
        assertThatThrownBy(() -> b.model(EXECUTION, 1)).hasMessage("TOKEN_LIMIT");
        first.close();
        assertThat(b.snapshot().models()).isZero();
        assertThat(b.snapshot().reservedTokens()).isZero();
        assertThat(b.snapshot().finalReserved()).isTrue();
    }

    @Test
    void fullToolCostIsReservedBeforeDispatchAndEveryNestedAttemptUsesSameLedger() {
        var b = budget(4, 3, 4, 100, new AtomicLong());
        try (var first = b.tool(new ExecutionBudget.Cost(3, 2, 50))) {
            var snapshot = b.snapshot();
            assertThatThrownBy(() -> b.tool(new ExecutionBudget.Cost(2, 0, 0))).hasMessage("REMOTE_LIMIT");
            assertThat(b.snapshot()).isEqualTo(snapshot);
            first.remoteAttempt();
            first.remoteAttempt();
            try (var model = first.model(25)) {
                model.start();
                model.settle(new ExecutionBudget.Usage(10L, 5L, 15L));
            }
            try (var model = first.model(25)) {
                model.start();
                // 缺少最终 usage 的重试尝试按最坏预留计量。
            }
            assertThatThrownBy(() -> first.model(1)).hasMessage("TOOL_PLAN_EXHAUSTED");
        }
        assertThat(b.snapshot().models()).isEqualTo(2);
        assertThat(b.snapshot().remote()).isEqualTo(2);
        assertThat(b.snapshot().chargedTokens()).isEqualTo(40);
        assertThat(b.snapshot().estimatedAttempts()).isEqualTo(1);
        assertThat(b.snapshot().reservedModels()).isZero();
        assertThat(b.snapshot().reservedRemote()).isZero();
        assertThat(b.snapshot().reservedTokens()).isZero();
    }

    @Test
    void toolCannotExceedDeclaredRemotePlanEvenWhenGlobalBudgetRemains() {
        var b = budget(8, 3, 10, 100, new AtomicLong());
        try (var tool = b.tool(new ExecutionBudget.Cost(1, 0, 0))) {
            tool.remoteAttempt();
            assertThatThrownBy(tool::remoteAttempt).hasMessage("TOOL_PLAN_EXHAUSTED");
        }
        assertThat(b.snapshot().remote()).isEqualTo(1);
    }

    @Test
    void alreadyAdmittedModelsRemainReservedWhenParentToolCloses() {
        var b = budget(4, 2, 2, 100, new AtomicLong());
        var tool = b.tool(new ExecutionBudget.Cost(2, 2, 50));
        var model = tool.model(25);
        tool.close();
        assertThat(b.snapshot().reservedModels()).isEqualTo(1);
        assertThat(b.snapshot().reservedTokens()).isEqualTo(25);
        model.start();
        model.close();
        assertThat(b.snapshot().chargedTokens()).isEqualTo(25);
        assertThat(b.snapshot().reservedTokens()).isZero();
        assertThatThrownBy(() -> tool.model(1)).hasMessage("PERMIT_CLOSED");
    }

    @ParameterizedTest
    @CsvSource({"20, 5, 25, 25, 0", "20, 5, , 40, 1", "20, , , 40, 1", ", , , 40, 1", "0, 0, 0, 0, 0"})
    void completeAndIncompleteUsageHaveExplicitAccounting(Long input, Long output, Long total,
                                                         long charged, int estimated) {
        var b = budget(3, 2, 2, 100, new AtomicLong());
        try (var call = b.model(EXECUTION, 40)) {
            call.start();
            call.settle(new ExecutionBudget.Usage(input, output, total));
        }
        assertThat(b.snapshot().chargedTokens()).isEqualTo(charged);
        assertThat(b.snapshot().estimatedAttempts()).isEqualTo(estimated);
    }

    @Test
    void inconsistentOrOverBoundUsageStopsFutureCallsWithoutHidingActualCost() {
        for (var usage : List.of(new ExecutionBudget.Usage(20L, 10L, 25L),
                new ExecutionBudget.Usage(20L, 30L, 50L), new ExecutionBudget.Usage(-1L, 10L, null))) {
            var b = budget(3, 2, 2, 100, new AtomicLong());
            try (var call = b.model(EXECUTION, 40)) {
                call.start();
                assertThatThrownBy(() -> call.settle(usage)).hasMessage("TOKEN_BOUND_VIOLATION");
            }
            assertThat(b.snapshot().chargedTokens()).isGreaterThanOrEqualTo(40);
            assertThat(b.snapshot().reservedTokens()).isZero();
            assertThatThrownBy(() -> b.model(FINALIZATION, 20)).hasMessage("TOKEN_BOUND_VIOLATION");
            b.requireCommitTime();
        }
    }

    @Test
    void cancellationBeforeDispatchReleasesReservationAndDoesNotInventAnAttempt() {
        var b = budget(3, 2, 2, 100, new AtomicLong());
        try (var model = b.model(FINALIZATION, 20)) {
            b.cancel();
            assertThatThrownBy(model::start).hasMessage("CANCELLED");
        }
        assertThat(b.snapshot().models()).isZero();
        assertThat(b.snapshot().chargedTokens()).isZero();
        assertThat(b.snapshot().reservedTokens()).isZero();
        assertThat(b.snapshot().finalReserved()).isTrue();
        b.requireCommitTime();
    }

    @Test
    void lateUsageStillSettlesButLateResultCannotBeAccepted() {
        var b = budget(3, 2, 2, 100, new AtomicLong());
        try (var call = b.model(EXECUTION, 40)) {
            call.start();
            b.cancel();
            call.settle(new ExecutionBudget.Usage(10L, 5L, 15L));
        }
        assertThat(b.snapshot().chargedTokens()).isEqualTo(15);
        assertThatThrownBy(() -> b.requireCurrentResult(EXECUTION)).hasMessage("CANCELLED");
        assertThatThrownBy(() -> b.tool(new ExecutionBudget.Cost(1, 0, 0))).hasMessage("CANCELLED");
    }

    @Test
    void absoluteDeadlineCannotRestartWithAFullPerCallTimeout() {
        AtomicLong now = new AtomicLong(94);
        var b = budget(4, 2, 2, 100, now);
        try (var first = b.model(EXECUTION, 20)) { first.start(); }
        now.set(96);
        assertThatThrownBy(() -> b.model(EXECUTION, 20)).hasMessage("DEADLINE");
        now.set(100);
        assertThatThrownBy(() -> b.requireCurrentResult(EXECUTION)).hasMessage("DEADLINE");
        try (var last = b.model(FINALIZATION, 20)) { last.start(); }
        now.set(130);
        assertThatThrownBy(() -> b.model(FINALIZATION, 20)).hasMessage("DEADLINE");
        b.requireCommitTime();
        now.set(150);
        assertThatThrownBy(b::requireCommitTime).hasMessage("COMMIT_DEADLINE");
    }

    @Test
    void adaptersObserveOnlyTheRemainingTimeOfTheirFrozenPhase() {
        AtomicLong now = new AtomicLong(94);
        var b = budget(4, 2, 2, 100, now);
        assertThat(b.remainingMillis(EXECUTION)).isEqualTo(6);
        assertThat(b.remainingMillis(FINALIZATION)).isEqualTo(36);
        now.set(100);
        assertThat(b.remainingMillis(EXECUTION)).isZero();
        assertThat(b.remainingMillis(FINALIZATION)).isEqualTo(30);
        now.set(130);
        assertThat(b.remainingMillis(FINALIZATION)).isZero();
        b.requireCommitTime();
        assertThat(b.snapshot().models()).isZero();
        assertThat(b.snapshot().chargedTokens()).isZero();
    }

    @Test
    void toolReservationsUseInputOrderBeforeParallelExecution() throws Exception {
        var b = budget(4, 3, 3, 100, new AtomicLong());
        var first = b.tool(new ExecutionBudget.Cost(2, 0, 0));
        assertThatThrownBy(() -> b.tool(new ExecutionBudget.Cost(2, 0, 0))).hasMessage("REMOTE_LIMIT");
        var third = b.tool(new ExecutionBudget.Cost(1, 0, 0));
        var start = new CountDownLatch(1);
        var finished = new CountDownLatch(2);
        List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (var permit : List.of(first, third)) tasks.add(executor.submit(() -> {
                try (permit) {
                    if (!start.await(1, TimeUnit.SECONDS)) throw new IllegalStateException("TEST_TIMEOUT");
                    permit.remoteAttempt();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                } finally { finished.countDown(); }
            }));
            start.countDown();
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
            for (var task : tasks) task.get(1, TimeUnit.SECONDS);
        }
        assertThat(b.snapshot().tools()).isEqualTo(2);
        assertThat(b.snapshot().remote()).isEqualTo(2);
        assertThat(b.snapshot().reservedRemote()).isZero();
    }

    @Test
    void aPermitCannotDoubleStartOrSettleAndClosingItTwiceCannotRefundTwice() {
        var b = budget(3, 2, 2, 100, new AtomicLong());
        var call = b.model(EXECUTION, 40);
        call.start();
        assertThatThrownBy(call::start).hasMessage("PERMIT_STATE");
        var settlement = call.settle(new ExecutionBudget.Usage(1L, 1L, 2L));
        assertThat(settlement).isEqualTo(new ExecutionBudget.Settlement(40, 2, ExecutionBudget.Basis.ACTUAL, true));
        assertThat(call.settlement()).isEqualTo(settlement);
        var snapshot = b.snapshot();
        assertThatThrownBy(() -> call.settle(null)).hasMessage("RECEIPT_DUPLICATE");
        call.close();
        call.close();
        assertThat(b.snapshot()).isEqualTo(snapshot);
        assertThat(call.settlement()).isEqualTo(settlement);
    }

    @Test
    void receiptProtocolSettlementBasisCoversActualEstimatedUnknownAndNotDispatched() {
        // 五个模型名额：四次执行尝试之外还要为终稿保留一个。
        var b = budget(5, 2, 2, 1000, new AtomicLong());
        var actual = b.model(EXECUTION, 40); actual.start();
        assertThat(actual.settle(new ExecutionBudget.Usage(10L, 5L, 15L)).basis()).isEqualTo(ExecutionBudget.Basis.ACTUAL);
        var estimated = b.model(EXECUTION, 40); estimated.start();
        var partial = estimated.settle(new ExecutionBudget.Usage(10L, null, null));
        assertThat(partial).isEqualTo(new ExecutionBudget.Settlement(40, 40, ExecutionBudget.Basis.ESTIMATED, true));
        assertThat(partial.estimated()).isTrue();
        var unknown = b.model(EXECUTION, 40); unknown.start(); unknown.close();
        assertThat(unknown.settlement()).isEqualTo(new ExecutionBudget.Settlement(40, 40, ExecutionBudget.Basis.UNKNOWN, true));
        var notDispatched = b.model(EXECUTION, 40);
        assertThat(notDispatched.settlement()).isNull();
        notDispatched.close();
        assertThat(notDispatched.settlement()).isEqualTo(new ExecutionBudget.Settlement(40, 0, ExecutionBudget.Basis.NOT_DISPATCHED, true));
        assertThat(b.snapshot().chargedTokens()).isEqualTo(95);
        assertThat(b.snapshot().estimatedAttempts()).isEqualTo(2);
        assertThat(b.snapshot().models()).isEqualTo(3);
        assertThat(b.snapshot().reservedTokens()).isZero();
    }

    @Test
    void aLateReceiptAfterConservativeCloseIsIgnoredWithoutRewritingTheLedgerOrReopeningThePermit() {
        var b = budget(3, 2, 2, 100, new AtomicLong());
        var call = b.model(EXECUTION, 40);
        call.start();
        call.close();
        var closed = b.snapshot();
        var late = call.settle(new ExecutionBudget.Usage(10L, 5L, 15L));
        assertThat(late).isEqualTo(new ExecutionBudget.Settlement(40, 40, ExecutionBudget.Basis.UNKNOWN, false));
        assertThat(late.accepted()).isFalse();
        assertThat(call.settlement().accepted()).isTrue();
        assertThat(b.snapshot()).isEqualTo(closed);
        assertThat(b.snapshot().chargedTokens()).isEqualTo(40);
        // 迟到的越界收据同样不改写账本，也不把 run 判成 TOKEN_BOUND_VIOLATION。
        assertThat(call.settle(new ExecutionBudget.Usage(100L, 100L, 200L)).accepted()).isFalse();
        assertThat(b.snapshot()).isEqualTo(closed);
        var unsent = b.model(EXECUTION, 40);
        assertThatThrownBy(() -> unsent.settle(new ExecutionBudget.Usage(1L, 1L, 2L))).hasMessage("PERMIT_STATE");
        unsent.close();
    }

    @Test
    void invalidLimitsAndOverflowingReservationsFailBeforeDispatch() {
        assertThatThrownBy(() -> new ExecutionBudget.Limits(0, 1, 1, 100, 20)).hasMessage("INVALID_LIMITS");
        assertThatThrownBy(() -> new ExecutionBudget.Deadlines(100, 90, 150, 1)).hasMessage("INVALID_DEADLINES");
        assertThatThrownBy(() -> new ExecutionBudget.Cost(0, 0, 10)).hasMessage("INVALID_COST");
        var b = budget(3, 2, 2, Long.MAX_VALUE, new AtomicLong());
        assertThatThrownBy(() -> b.model(EXECUTION, Long.MAX_VALUE)).hasMessage("TOKEN_LIMIT");
        assertThat(b.snapshot().reservedTokens()).isZero();
    }
}
