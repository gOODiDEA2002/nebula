package io.nebula.ai.agent.metrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 指标实现只负责计量与标签收敛；任何越界值都必须归一，不得把调用方文本带进维度。 */
class MicrometerAgentMetricsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(registry);

    @Test
    void runsModelCallsToolsAndCommitsAreCountedUnderFixedMeterNames() {
        metrics.recordRun("COMPLETED", false, 5_000_000L);
        metrics.recordRun("COMPLETED", true, 1_000_000L);
        metrics.recordModelAttempt(ExecutionBudget.Purpose.EXECUTION,
                new ExecutionBudget.Settlement(100, 42, ExecutionBudget.Basis.ACTUAL, true), 2_000_000L);
        metrics.recordToolCall("OK", null, true, 3_000_000L);
        metrics.recordCommit("COMMITTED", 4_000_000L);

        assertThat(registry.get(MicrometerAgentMetrics.RUN_TIMER).tag("status", "COMPLETED").tag("reused", "false")
                .timer().count()).isEqualTo(1);
        assertThat(registry.get(MicrometerAgentMetrics.RUN_TIMER).tag("reused", "true").timer().count()).isEqualTo(1);
        assertThat(registry.get(MicrometerAgentMetrics.MODEL_TIMER).tag("purpose", "execution").tag("basis", "actual")
                .timer().totalTime(TimeUnit.MILLISECONDS)).isEqualTo(2.0);
        assertThat(registry.get(MicrometerAgentMetrics.MODEL_TOKENS).tag("basis", "actual").tag("estimated", "false")
                .counter().count()).isEqualTo(42.0);
        assertThat(registry.get(MicrometerAgentMetrics.TOOL_TIMER).tag("status", "OK").tag("code", "none")
                .tag("dispatched", "true").timer().count()).isEqualTo(1);
        assertThat(registry.get(MicrometerAgentMetrics.COMMIT_TIMER).tag("outcome", "COMMITTED").timer().count()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({ "ACTUAL,false", "ESTIMATED,true", "UNKNOWN,true", "NOT_DISPATCHED,false" })
    void everySettlementBasisIsAFixedLabelAndOnlyChargedTokensAreCounted(String basis, boolean estimated) {
        var settlement = new ExecutionBudget.Settlement(100, 7, ExecutionBudget.Basis.valueOf(basis), true);
        metrics.recordModelAttempt(ExecutionBudget.Purpose.FINALIZATION, settlement, 1_000_000L);

        String label = basis.toLowerCase(java.util.Locale.ROOT);
        assertThat(registry.get(MicrometerAgentMetrics.MODEL_TIMER).tag("purpose", "finalization").tag("basis", label)
                .timer().count()).isEqualTo(1);
        assertThat(registry.get(MicrometerAgentMetrics.MODEL_TOKENS).tag("basis", label)
                .tag("estimated", Boolean.toString(estimated)).counter().count()).isEqualTo(7.0);
    }

    @Test
    void zeroChargedTokensDoNotCreateATokenSeriesAndMissingSettlementStaysBounded() {
        metrics.recordModelAttempt(ExecutionBudget.Purpose.EXECUTION,
                new ExecutionBudget.Settlement(100, 0, ExecutionBudget.Basis.NOT_DISPATCHED, false), 1_000_000L);
        metrics.recordModelAttempt(null, null, -5L);

        assertThat(registry.find(MicrometerAgentMetrics.MODEL_TOKENS).counters()).isEmpty();
        assertThat(registry.get(MicrometerAgentMetrics.MODEL_TIMER).tag("purpose", MicrometerAgentMetrics.OTHER)
                .tag("basis", MicrometerAgentMetrics.OTHER).timer().count()).isEqualTo(1);
        // 负数耗时来自时钟回拨，只能记为 0，不得写入负值污染分位数。
        assertThat(registry.get(MicrometerAgentMetrics.MODEL_TIMER).tag("purpose", MicrometerAgentMetrics.OTHER)
                .timer().totalTime(TimeUnit.NANOSECONDS)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = { "run-8f1c-2b40", "企业A 的运行", "SELECT * FROM runs", "" })
    void unlistedStatusAndErrorTextNeverBecomeLabelValues(String hostile) {
        metrics.recordRun(hostile, false, 1L);
        metrics.recordToolCall(hostile, hostile, false, 1L);
        metrics.recordCommit(hostile, 1L);
        metrics.recordSourceFailure(hostile);
        metrics.recordBudgetRejection(AgentMetrics.Stage.TOOL, hostile);
        metrics.recordRecovery(hostile, true, 1L);

        assertThat(registry.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream())
                .map(io.micrometer.core.instrument.Tag::getValue)).doesNotContain(hostile);
        assertThat(registry.get(MicrometerAgentMetrics.RUN_TIMER).tag("status", MicrometerAgentMetrics.OTHER).timer().count()).isEqualTo(1);
        assertThat(registry.get(MicrometerAgentMetrics.TOOL_TIMER).tag("status", MicrometerAgentMetrics.OTHER)
                .tag("code", MicrometerAgentMetrics.OTHER).timer().count()).isEqualTo(1);
        assertThat(registry.get(MicrometerAgentMetrics.SOURCE_FAILURES).tag("status", MicrometerAgentMetrics.OTHER).counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerAgentMetrics.BUDGET_REJECTIONS).tag("stage", "tool")
                .tag("code", MicrometerAgentMetrics.OTHER).counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerAgentMetrics.EXPIRED_UNFINALIZED).counter().count()).isEqualTo(1.0);
    }

    @Test
    void everyFrozenToolAndBudgetCodeKeepsItsOwnSeries() {
        MicrometerAgentMetrics.TOOL_ERRORS.forEach(code -> metrics.recordToolCall("FAILED", code, true, 1L));
        MicrometerAgentMetrics.BUDGET_CODES.forEach(code -> metrics.recordBudgetRejection(AgentMetrics.Stage.MODEL, code));

        assertThat(registry.find(MicrometerAgentMetrics.TOOL_TIMER).timers()).hasSize(MicrometerAgentMetrics.TOOL_ERRORS.size());
        assertThat(registry.find(MicrometerAgentMetrics.TOOL_TIMER).timers().stream()
                .map(timer -> timer.getId().getTag("code"))).doesNotContain(MicrometerAgentMetrics.OTHER);
        assertThat(registry.find(MicrometerAgentMetrics.BUDGET_REJECTIONS).counters()).hasSize(MicrometerAgentMetrics.BUDGET_CODES.size());
    }

    @Test
    void recoveryCountsExpiredButUnfinalizedSeparatelyFromNormalOutcomes() {
        metrics.recordRecovery("FINALIZED", false, 1L);
        metrics.recordRecovery("CONFLICT", true, 1L);
        metrics.recordRecovery("NOOP", false, 1L);

        assertThat(registry.find(MicrometerAgentMetrics.RECOVERY_TIMER).timers()).hasSize(3);
        assertThat(registry.get(MicrometerAgentMetrics.EXPIRED_UNFINALIZED).tag("outcome", "CONFLICT").counter().count()).isEqualTo(1.0);
        assertThat(registry.find(MicrometerAgentMetrics.EXPIRED_UNFINALIZED).counters()).hasSize(1);
    }

    @Test
    void poolGaugesReadLiveWatermarksAndAreRemovedOnRelease() throws Exception {
        var release = new CountDownLatch(1);
        var running = new CountDownLatch(1);
        try (var pool = new SourceExecutionPool(1, 4)) {
            var handle = metrics.registerPool(AgentMetrics.PoolRole.SOURCE, pool);
            pool.execute(() -> { running.countDown(); try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
            assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
            pool.execute(() -> { });

            assertThat(registry.get(MicrometerAgentMetrics.POOL_ACTIVE).tag("pool", "source").gauge().value()).isEqualTo(1.0);
            assertThat(registry.get(MicrometerAgentMetrics.POOL_QUEUED).tag("pool", "source").gauge().value()).isEqualTo(1.0);
            release.countDown();
            handle.close();
            assertThat(registry.find(MicrometerAgentMetrics.POOL_ACTIVE).gauges()).isEmpty();
            assertThat(registry.find(MicrometerAgentMetrics.POOL_QUEUED).gauges()).isEmpty();
        }
    }

    @Test
    void poolRejectionsAndLedgerFailuresAreCountedPerRole() {
        metrics.recordPoolRejection(AgentMetrics.PoolRole.MODEL);
        metrics.recordPoolRejection(AgentMetrics.PoolRole.SOURCE);
        metrics.recordPoolRejection(null);
        metrics.recordLedgerSettleFailure();

        assertThat(registry.get(MicrometerAgentMetrics.POOL_REJECTIONS).tag("pool", "model").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerAgentMetrics.POOL_REJECTIONS).tag("pool", "source").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerAgentMetrics.POOL_REJECTIONS).tag("pool", MicrometerAgentMetrics.OTHER).counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerAgentMetrics.LEDGER_FAILURES).tag("operation", "settled").counter().count()).isEqualTo(1.0);
    }

    @Test
    void allEmittedMeterNamesStayInsideTheAgentNamespace() {
        metrics.recordRun("FAILED", false, 1L);
        metrics.recordToolCall("TIMED_OUT", "TOOL_TIMEOUT", true, 1L);
        metrics.recordCommit("UNCONFIRMED", 1L);
        metrics.recordSourceFailure("FAILED");
        metrics.recordBudgetRejection(AgentMetrics.Stage.COMMIT, "COMMIT_DEADLINE");
        metrics.recordRecovery("NOOP", false, 1L);
        metrics.recordLedgerSettleFailure();
        metrics.recordPoolRejection(AgentMetrics.PoolRole.RAG);

        assertThat(registry.getMeters().stream().map(Meter::getId).map(Meter.Id::getName))
                .isNotEmpty().allMatch(name -> name.startsWith("nebula.agent."));
    }

    @Test
    void noopImplementationRecordsNothingAndReturnsAClosableHandle() throws Exception {
        var noop = NoopAgentMetrics.INSTANCE;
        try (var pool = new SourceExecutionPool(1, 1)) {
            noop.recordRun("COMPLETED", false, 1L);
            noop.recordToolCall("OK", null, true, 1L);
            noop.registerPool(AgentMetrics.PoolRole.MODEL, pool).close();
        }
        assertThat(registry.getMeters()).isEmpty();
        assertThat(List.of(AgentMetrics.Stage.values())).containsExactly(AgentMetrics.Stage.MODEL,
                AgentMetrics.Stage.TOOL, AgentMetrics.Stage.COMMIT, AgentMetrics.Stage.RECOVERY);
    }
}
