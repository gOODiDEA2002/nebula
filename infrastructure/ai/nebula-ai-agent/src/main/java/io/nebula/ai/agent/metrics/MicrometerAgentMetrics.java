package io.nebula.ai.agent.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 基于 Micrometer 的 Agent 指标实现。模块内只有本类 import {@code io.micrometer}，装配层用
 * {@code @ConditionalOnClass(MeterRegistry)} 守护加载。
 * <p>
 * 标签值全部经白名单归一：不在白名单内的值记为 {@code other}，保证任何调用方错误都不会把
 * runId、错误原文或业务标识写进标签维度。所有 meter 名固定为 {@code nebula.agent.*}。
 */
public final class MicrometerAgentMetrics implements AgentMetrics {
    public static final String RUN_TIMER = "nebula.agent.run.duration";
    public static final String MODEL_TIMER = "nebula.agent.model.duration";
    public static final String MODEL_TOKENS = "nebula.agent.model.tokens";
    public static final String TOOL_TIMER = "nebula.agent.tool.duration";
    public static final String SOURCE_FAILURES = "nebula.agent.source.failures";
    public static final String COMMIT_TIMER = "nebula.agent.commit.duration";
    public static final String BUDGET_REJECTIONS = "nebula.agent.budget.rejections";
    public static final String POOL_REJECTIONS = "nebula.agent.pool.rejections";
    public static final String POOL_ACTIVE = "nebula.agent.pool.active";
    public static final String POOL_QUEUED = "nebula.agent.pool.queued";
    public static final String LEDGER_FAILURES = "nebula.agent.ledger.failures";
    public static final String RECOVERY_TIMER = "nebula.agent.recovery.duration";
    public static final String EXPIRED_UNFINALIZED = "nebula.agent.recovery.expired_unfinalized";

    public static final String OTHER = "other";
    public static final String NONE = "none";

    public static final Set<String> RUN_STATUSES = Set.of("COMPLETED", "PARTIAL", "FAILED", "CANCELLED", "CLARIFIED", "UNCONFIRMED", "REJECTED");
    public static final Set<String> TOOL_STATUSES = Set.of("OK", "EMPTY", "PARTIAL", "DENIED", "SCOPE_REJECTED", "FAILED", "TIMED_OUT", "CANCELLED");
    public static final Set<String> TOOL_ERRORS = Set.of("IDENTITY_SCOPE_MISMATCH", "RUN_TERMINAL", "CATALOG_REVISION_MISMATCH",
            "DUPLICATE_INVOCATION", "UNKNOWN_WIRE_NAME", "TOOL_POLICY", "SCOPE_DENIED", "MODEL_DATA_CLASS_DENIED", "CALL_POLICY_DENIED",
            "CATALOG_DENIED", "INVALID_ARGUMENTS", "SCOPE_REJECTED", "LATE_SCOPE_REJECTION", "TOOL_EXECUTION_FAILED", "INVALID_TOOL_RECEIPT",
            "SOURCE_REUSE_CLAIMED", "INVALID_PROJECTION_COVERAGE", "SOURCE_REPORTED_FAILURE", "SOURCE_PARTIAL", "CANCELLED", "TOOL_TIMEOUT",
            "SOURCE_CAPACITY", "TOOL_BATCH_FAILED", "TOOL_RESPONSE_LIMIT", "MODEL_LIMIT", "TOOL_LIMIT", "REMOTE_LIMIT", "TOKEN_LIMIT", "DEADLINE",
            "TOKEN_BOUND_VIOLATION", "TOOL_PLAN_EXHAUSTED");
    public static final Set<String> COMMIT_OUTCOMES = Set.of("COMMITTED", "CONFLICT", "UNCONFIRMED", "ACK_MISMATCH", "POSITION_MISMATCH", "COMMIT_DEADLINE");
    public static final Set<String> BUDGET_CODES = Set.of("MODEL_LIMIT", "TOOL_LIMIT", "REMOTE_LIMIT", "TOKEN_LIMIT", "DEADLINE", "CANCELLED",
            "TOOL_PLAN_EXHAUSTED", "TOKEN_BOUND_VIOLATION", "CONTEXT_LIMIT", "COMMIT_DEADLINE");
    public static final Set<String> RECOVERY_OUTCOMES = Set.of("FINALIZED", "NOOP", "CONFLICT", "UNCONFIRMED");

    private final MeterRegistry registry;

    public MicrometerAgentMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "MeterRegistry 不能为空");
    }

    @Override public void recordRun(String status, boolean reused, long durationNanos) {
        timer(RUN_TIMER, Tags.of("status", allowed(status, RUN_STATUSES), "reused", Boolean.toString(reused)), durationNanos);
    }

    @Override public void recordModelAttempt(ExecutionBudget.Purpose purpose, ExecutionBudget.Settlement settlement, long durationNanos) {
        String basis = settlement == null ? OTHER : settlement.basis().name().toLowerCase(Locale.ROOT);
        String purposeTag = purpose == null ? OTHER : purpose.name().toLowerCase(Locale.ROOT);
        timer(MODEL_TIMER, Tags.of("purpose", purposeTag, "basis", basis), durationNanos);
        if (settlement != null && settlement.chargedTokens() > 0) {
            Counter.builder(MODEL_TOKENS).tag("purpose", purposeTag).tag("basis", basis)
                    .tag("estimated", Boolean.toString(settlement.estimated())).register(registry).increment(settlement.chargedTokens());
        }
    }

    @Override public void recordToolCall(String status, String errorCode, boolean dispatched, long durationNanos) {
        timer(TOOL_TIMER, Tags.of("status", allowed(status, TOOL_STATUSES), "code", errorCode == null ? NONE : allowed(errorCode, TOOL_ERRORS),
                "dispatched", Boolean.toString(dispatched)), durationNanos);
    }

    @Override public void recordSourceFailure(String status) {
        Counter.builder(SOURCE_FAILURES).tag("status", allowed(status, TOOL_STATUSES)).register(registry).increment();
    }

    @Override public void recordCommit(String outcome, long durationNanos) {
        timer(COMMIT_TIMER, Tags.of("outcome", allowed(outcome, COMMIT_OUTCOMES)), durationNanos);
    }

    @Override public void recordBudgetRejection(Stage stage, String code) {
        Counter.builder(BUDGET_REJECTIONS).tag("stage", lower(stage)).tag("code", allowed(code, BUDGET_CODES)).register(registry).increment();
    }

    @Override public void recordPoolRejection(PoolRole role) {
        Counter.builder(POOL_REJECTIONS).tag("pool", lower(role)).register(registry).increment();
    }

    @Override public void recordLedgerSettleFailure() {
        Counter.builder(LEDGER_FAILURES).tag("operation", "settled").register(registry).increment();
    }

    @Override public void recordRecovery(String outcome, boolean expiredUnfinalized, long durationNanos) {
        timer(RECOVERY_TIMER, Tags.of("outcome", allowed(outcome, RECOVERY_OUTCOMES)), durationNanos);
        if (expiredUnfinalized) {
            Counter.builder(EXPIRED_UNFINALIZED).tag("outcome", allowed(outcome, RECOVERY_OUTCOMES)).register(registry).increment();
        }
    }

    @Override public AutoCloseable registerPool(PoolRole role, SourceExecutionPool pool) {
        Objects.requireNonNull(pool);
        Tags tags = Tags.of("pool", lower(role));
        List<Meter> meters = new ArrayList<>();
        meters.add(Gauge.builder(POOL_ACTIVE, pool, SourceExecutionPool::active).tags(tags).strongReference(true).register(registry));
        meters.add(Gauge.builder(POOL_QUEUED, pool, SourceExecutionPool::queued).tags(tags).strongReference(true).register(registry));
        return () -> meters.forEach(registry::remove);
    }

    private void timer(String name, Tags tags, long durationNanos) {
        Timer.builder(name).tags(tags).register(registry).record(Math.max(0, durationNanos), TimeUnit.NANOSECONDS);
    }

    private static String allowed(String value, Set<String> whitelist) {
        return value != null && whitelist.contains(value) ? value : OTHER;
    }

    private static String lower(Enum<?> value) {
        return value == null ? OTHER : value.name().toLowerCase(Locale.ROOT);
    }
}
