package io.nebula.ai.agent.context;

import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.internal.BoundedCallScope;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentModelProfile;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;
import io.nebula.ai.agent.model.CancellationSignal;
import java.util.concurrent.CancellationException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 主模型与工具子模型共用同一执行资源和账本；传输实际发送时才 start 许可。
 * 每次尝试先写尝试账本再进入排队与发送，保证崩溃窗口内的成本上界可追溯（D-2、NB-D04）。
 */
public final class AgentModelExecutor implements AutoCloseable {
    private final SourceExecutionPool ledgerPool;
    private final BoundedCallScope ledgerCalls;
    private static final long OPEN_TIMEOUT = TimeUnit.SECONDS.toNanos(1);
    private static final long SETTLE_TIMEOUT = TimeUnit.MILLISECONDS.toNanos(100);
    private final AgentModelGateway gateway;
    private final ModelInputMeter meter;
    private final AgentAttemptLedger ledger;
    private final AgentMetrics metrics;
    private final BoundedCallScope calls;
    /** 模型阶段可观测的预算拒绝码；其余 IllegalStateException 是协议或供应商失败，不计入预算指标。 */
    private static final Set<String> BUDGET_CODES = Set.of("MODEL_LIMIT", "TOOL_LIMIT", "REMOTE_LIMIT", "TOKEN_LIMIT", "DEADLINE",
            "CANCELLED", "TOKEN_BOUND_VIOLATION", "TOOL_PLAN_EXHAUSTED", "CONTEXT_LIMIT");

    public AgentModelExecutor(AgentModelGateway gateway, ModelInputMeter meter, SourceExecutionPool modelPool,
                              AgentAttemptLedger ledger) {
        this(gateway, meter, modelPool, ledger, NoopAgentMetrics.INSTANCE);
    }

    public AgentModelExecutor(AgentModelGateway gateway, ModelInputMeter meter, SourceExecutionPool modelPool,
                              AgentAttemptLedger ledger, AgentMetrics metrics) {
        this(gateway, meter, modelPool, ledger, metrics, 4, 16);
    }

    public AgentModelExecutor(AgentModelGateway gateway, ModelInputMeter meter, SourceExecutionPool modelPool,
                              AgentAttemptLedger ledger, AgentMetrics metrics, int ledgerConcurrency, int ledgerQueueCapacity) {
        this.gateway = Objects.requireNonNull(gateway); this.meter = Objects.requireNonNull(meter);
        this.ledger = Objects.requireNonNull(ledger); this.metrics = Objects.requireNonNull(metrics);
        io.nebula.ai.agent.internal.ProtocolValues.id(meter.id());
        calls = new BoundedCallScope(Objects.requireNonNull(modelPool), System::nanoTime);
        ledgerPool = SourceExecutionPool.ledger(ledgerConcurrency, ledgerQueueCapacity);
        ledgerCalls = new BoundedCallScope(ledgerPool, System::nanoTime);
    }

    @Override
    public void close() {
        ledgerPool.close();
    }

    public ChatResponse call(ChatRequest request, AgentExecutionContext context,
                             AgentModelProfile profile, ExecutionBudget.Purpose purpose) throws Exception {
        Objects.requireNonNull(request); Objects.requireNonNull(context); Objects.requireNonNull(profile); Objects.requireNonNull(purpose);
        long started = System.nanoTime();
        try {
            return call(request, context, profile, purpose, started);
        } catch (IllegalStateException failure) {
            // 消息可能为空（第三方或 SDK 抛出的无消息 IllegalStateException）；记录指标不得改写原异常。
            String code = failure.getMessage();
            if (code != null && BUDGET_CODES.contains(code)) metrics.recordBudgetRejection(AgentMetrics.Stage.MODEL, code);
            throw failure;
        } catch (RejectedExecutionException poolFull) {
            metrics.recordPoolRejection(AgentMetrics.PoolRole.MODEL);
            throw poolFull;
        }
    }

    private ChatResponse call(ChatRequest request, AgentExecutionContext context, AgentModelProfile profile,
                              ExecutionBudget.Purpose purpose, long started) throws Exception {
        long deadline = Math.min(started + profile.timeout().toNanos(), phaseDeadline(context, purpose));
        if (!profile.model().equals(request.getModel()) || request.getMaxTokens() == null
                || request.getMaxTokens() < 1 || request.getMaxTokens() > profile.maxOutputTokens()) {
            throw new IllegalArgumentException("MODEL_PROFILE_MISMATCH");
        }
        if (context.hasToolPermit() && purpose != ExecutionBudget.Purpose.EXECUTION) throw new IllegalArgumentException("TOOL_FINALIZATION_DENIED");
        long upper = meter.tokenUpperBound(request);
        if (upper < request.getMaxTokens() || upper > profile.contextTokenLimit()) throw new IllegalStateException("CONTEXT_LIMIT");
        try (var permit = context.hasToolPermit() ? context.toolPermit().model(upper) : context.budget().model(purpose, upper)) {
            var attempt = new AgentAttemptLedger.Attempt(context.identity().runId(), context.executionId(), UUID.randomUUID().toString(),
                    profile.profileId(), profile.model(), purpose, upper, context.now());
            boolean opened = false;
            try {
                openLedger(attempt, context, deadline);
                opened = true;
                return dispatch(request, context, purpose, permit, deadline);
            } finally {
                permit.close();
                var settlement = permit.settlement();
                metrics.recordModelAttempt(purpose, settlement, System.nanoTime() - started);
                if (opened) settleLedger(attempt, settlement, context);
            }
        }
    }

    private static long phaseDeadline(AgentExecutionContext context, ExecutionBudget.Purpose purpose) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(context.budget().remainingMillis(purpose));
    }

    private void openLedger(AgentAttemptLedger.Attempt attempt, AgentExecutionContext context, long deadline)
            throws InterruptedException {
        long until = Math.min(deadline, Math.min(phaseDeadline(context, attempt.purpose()), System.nanoTime() + OPEN_TIMEOUT));
        try {
            ledgerCalls.call(context.cancellation(), until, local -> {
                ledger.opened(attempt);
                return null;
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception failure) {
            if (context.cancellation().isCancelled()) throw new CancellationException();
            throw new IllegalStateException("ATTEMPT_LEDGER_UNAVAILABLE", failure);
        }
    }

    private ChatResponse dispatch(ChatRequest request, AgentExecutionContext context, ExecutionBudget.Purpose purpose,
                                  ExecutionBudget.ModelPermit permit, long deadline) throws Exception {
        long until = Math.min(deadline, phaseDeadline(context, purpose));
        ChatResponse response;
        // 先关闭许可，再让调用域中断传输；否则中断回调可能抢先结算迟到收据。
        try (var parentCancellation = context.cancellation().register(permit::close)) {
            response = calls.call(context.cancellation(), until, local -> {
                try (var modelContext = context.forModel(permit, local); var cancellation = local.register(permit::close)) {
                    modelContext.requireActive();
                    try { return gateway.nextTurn(request, modelContext); }
                    catch (java.util.concurrent.CancellationException cancelled) { throw cancelled; }
                    catch (RuntimeException providerFailure) {
                        // 预算/取消优先；供应商的运行时异常不能被误判为业务策略失败。
                        modelContext.requireActive();
                        throw new IllegalStateException("MODEL_FAILED", providerFailure);
                    }
                }
            });
        }
        if (!permit.isStarted()) throw new IllegalStateException("MODEL_NOT_DISPATCHED");
        if (response == null) throw new IllegalStateException("INVALID_MODEL_RESPONSE");
        var usage = response.getUsage();
        permit.settle(usage == null ? null : new ExecutionBudget.Usage(asLong(usage.getPromptTokens()),
                asLong(usage.getCompletionTokens()), asLong(usage.getTotalTokens())));
        context.budget().requireCurrentResult(purpose);
        if (context.cancellation().isCancelled()) throw new java.util.concurrent.CancellationException();
        return response;
    }

    /** 结清记录尽力而为：账本写失败不能改变运行结果，未结清记录按上界计。 */
    private void settleLedger(AgentAttemptLedger.Attempt attempt, ExecutionBudget.Settlement settlement, AgentExecutionContext context) {
        if (settlement == null) return;
        try {
            // 模型取消或超时后仍需要写入已确定的计费依据，结算只受阶段余量和自身上限约束。
            long until = Math.min(phaseDeadline(context, attempt.purpose()), System.nanoTime() + SETTLE_TIMEOUT);
            var at = context.now();
            ledgerCalls.call(new CancellationSignal(), until, local -> {
                ledger.settled(attempt, settlement, at);
                return null;
            });
        } catch (Exception ignored) {
            // 只计数不抛出，否则会把已结清的成本再次暴露为运行失败。
            metrics.recordLedgerSettleFailure();
        }
    }

    private static Long asLong(Integer value) { return value == null ? null : value.longValue(); }
}
