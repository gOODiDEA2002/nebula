package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.internal.BoundedCallScope;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.schema.ProtocolCodec;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.nebula.ai.agent.internal.ExecutionValues.FAILURES;

/** 工具唯一执行入口：预检、许可、有界调用、实耗核对和白名单投影。业务接收与提交由 Runtime 串行负责。 */
@Slf4j
public final class ToolExecutor {
    private final ToolCatalogSnapshot catalog;
    private final Map<String, ToolBinding> bindings;
    private final AgentToolPolicy policy;
    private final BoundedCallScope calls;
    private final AgentMetrics metrics;
    private final Set<String> invocationIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public ToolExecutor(ToolCatalogSnapshot catalog, List<ToolBinding> bindings,
                        AgentToolPolicy policy, SourceExecutionPool pool) {
        this(catalog, bindings, policy, pool, NoopAgentMetrics.INSTANCE);
    }

    public ToolExecutor(ToolCatalogSnapshot catalog, List<ToolBinding> bindings,
                        AgentToolPolicy policy, SourceExecutionPool pool, AgentMetrics metrics) {
        this.catalog = Objects.requireNonNull(catalog);
        this.policy = Objects.requireNonNull(policy);
        this.metrics = Objects.requireNonNull(metrics);
        this.calls = new BoundedCallScope(Objects.requireNonNull(pool), System::nanoTime);
        Map<String, ToolBinding> registered = new HashMap<>();
        for (ToolBinding binding : bindings) {
            var descriptor = binding.descriptor();
            if (!descriptor.equals(catalog.descriptor(descriptor.toolId()))
                    || registered.putIfAbsent(descriptor.toolId(), binding) != null) {
                throw new IllegalArgumentException("EXECUTOR_BINDING_MISMATCH");
            }
        }
        if (registered.size() != catalog.descriptors().size()) throw new IllegalArgumentException("EXECUTOR_BINDING_MISSING");
        this.bindings = Map.copyOf(registered);
    }

    public AgentToolResult execute(AgentRunView run, ToolInvocation invocation,
                                   Set<String> phaseTools, AgentExecutionContext context) {
        return complete(prepare(run, invocation, phaseTools, context));
    }

    /** 整轮按原顺序预留；仅调用方已确认互不依赖的工具才能 parallel=true。 */
    public List<AgentToolResult> executeBatch(AgentRunView run, List<ToolInvocation> invocations,
                                             Set<String> phaseTools, AgentExecutionContext context, boolean parallel) {
        invocations = List.copyOf(invocations);
        if (invocations.isEmpty() || invocations.size() > 128) throw new IllegalArgumentException("TOOL_BATCH_LIMIT");
        var attempts = new java.util.ArrayList<Attempt>();
        try {
            for (var call : invocations) attempts.add(prepare(run, call, phaseTools, context));
            if (!parallel) return attempts.stream().map(this::complete).toList();
            // 每批最多 128 个等待者；真实来源仍使用显式有界池，不能在该池上嵌套等待自身。
            try (var waiters = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var jobs = attempts.stream().map(attempt -> waiters.submit(() -> complete(attempt))).toList();
                var results = new java.util.ArrayList<AgentToolResult>();
                try {
                    for (var job : jobs) results.add(job.get());
                    return List.copyOf(results);
                } catch (InterruptedException interrupted) {
                    jobs.forEach(job -> job.cancel(true));
                    Thread.currentThread().interrupt();
                    return attempts.stream().map(attempt -> record(attempt, attempt.failure("CANCELLED", "CANCELLED"))).toList();
                } catch (java.util.concurrent.ExecutionException failure) {
                    jobs.forEach(job -> job.cancel(true));
                    return attempts.stream().map(attempt -> record(attempt, attempt.failure("FAILED", "TOOL_BATCH_FAILED"))).toList();
                }
            }
        } finally {
            attempts.forEach(attempt -> { if (attempt.permit != null) attempt.permit.abort(); });
        }
    }

    private Attempt prepare(AgentRunView run, ToolInvocation invocation,
                            Set<String> phaseTools, AgentExecutionContext context) {
        Objects.requireNonNull(run); Objects.requireNonNull(invocation); Objects.requireNonNull(context);
        var attempt = new Attempt(invocation, context);
        try {
            context.requireActive();
            if (!run.runId().equals(context.identity().runId()) || !run.runId().equals(invocation.runId())) {
                throw reject("DENIED", "IDENTITY_SCOPE_MISMATCH");
            }
            if (!Set.of("CREATED", "RUNNING").contains(run.snapshot().status())) throw reject("DENIED", "RUN_TERMINAL");
            if (!run.snapshot().catalog().equals(catalog.descriptors())) throw reject("DENIED", "CATALOG_REVISION_MISMATCH");
            attempt.permit = context.budget().proposal();
            if (!invocationIds.add(invocation.invocationId())) throw reject("DENIED", "DUPLICATE_INVOCATION");
            ToolCatalogSnapshot.Descriptor descriptor;
            try {
                descriptor = catalog.authorize(invocation.wireName(), invocation.catalogRevision(),
                        context.identity(), Set.copyOf(phaseTools), true);
            } catch (IllegalArgumentException denied) {
                throw reject("DENIED", catalogCode(denied));
            }
            attempt.binding = bindings.get(descriptor.toolId());
            Map<String, Object> arguments;
            try {
                arguments = invocation.arguments();
                catalog.validateInput(descriptor.toolId(), arguments);
            } catch (IllegalArgumentException invalid) {
                throw reject("FAILED", "INVALID_ARGUMENTS");
            }
            ToolDecision decision = Objects.requireNonNull(policy.authorize(run, new ResolvedTool(descriptor), invocation));
            if (!decision.allowed()) throw reject("DENIED", "CALL_POLICY_DENIED");
            ToolCallPlan plan = Objects.requireNonNull(attempt.binding.planner().plan(run, arguments, context));
            attempt.subjects = plan.subjectRefs();
            if (!plan.scopeAllowed()) throw reject("SCOPE_REJECTED", "SCOPE_REJECTED");
            attempt.scopePassed = true;
            attempt.requireDeliverable(attempt.failureResult("FAILED", "TOOL_EXECUTION_FAILED"));
            attempt.permit.plan(plan.cost());
            return attempt;
        } catch (Exception failure) {
            attempt.early = failed(attempt, failure);
            return attempt;
        }
    }

    /** 每次尝试只记一次指标；无法交付的结果（超限）也按 FAILED 记，让运行侧终止原因与指标一致。 */
    private AgentToolResult complete(Attempt attempt) {
        try {
            return record(attempt, deliver(attempt));
        } catch (RuntimeException undeliverable) {
            if (attempt.recorded.compareAndSet(false, true)) {
                metrics.recordToolCall("FAILED", "TOOL_RESPONSE_LIMIT", attempt.dispatched.get(), System.nanoTime() - attempt.started);
            }
            throw undeliverable;
        }
    }

    private AgentToolResult record(Attempt attempt, AgentToolResult result) {
        if (attempt.recorded.compareAndSet(false, true)) {
            String code = result.error() == null ? null : result.error().code();
            metrics.recordToolCall(result.status(), code, attempt.dispatched.get(), System.nanoTime() - attempt.started);
            if (result.error() != null) log.warn("agent run {} tool {} failed, reason={}, dispatched={}",
                    attempt.context.identity().runId(), result.toolId(), code, attempt.dispatched.get());
        }
        return result;
    }

    private AgentToolResult deliver(Attempt attempt) {
        if (attempt.early != null) return attempt.early;
        AgentExecutionContext context = attempt.context;
        ToolInvocation invocation = attempt.invocation;
        var descriptor = attempt.binding.descriptor();
        try {
            context.requireActive();
            AgentToolResult raw = invoke(attempt);
            attempt.permit.abort();
            context.requireActive();
            validateReceipt(attempt, raw);
            if (FAILURES.contains(raw.status())) {
                // 失败结果的任意 modelView 也不能越过投影；只发布标准安全错误。
                metrics.recordSourceFailure(raw.status());
                return attempt.sourceFailure(raw);
            }
            ToolProjection projection = attempt.binding.projector().project(raw, context);
            validateProjection(raw, projection);
            String status = projection.coverage().complete() ? raw.status() : "PARTIAL";
            var result = new AgentToolResult("1.0", context.identity().runId(), invocation.invocationId(), descriptor.toolId(),
                    status, projection.modelView(), projection.artifacts(), projection.coverage(), attempt.usage(), raw.sourceTrace(),
                    raw.error() == null ? null : new ToolError("SOURCE_PARTIAL", false));
            catalog.validateOutput(descriptor.toolId(), result.modelView());
            ProtocolCodec.modelReply(result, attempt.binding.limits());
            context.requireActive();
            return result;
        } catch (Exception failure) {
            return failed(attempt, failure);
        } finally {
            if (attempt.permit != null) attempt.permit.abort();
        }
    }

    private AgentToolResult failed(Attempt attempt, Exception failure) {
        if (failure instanceof ToolFailure rejected) return attempt.failure(rejected.status, rejected.code, rejected.retryable);
        if (failure instanceof InterruptedException || failure instanceof CancellationException
                || attempt.context.cancellation().isCancelled()) return attempt.failure("CANCELLED", "CANCELLED");
        if (failure instanceof ToolContractRejectedException rejected) {
            return attempt.failure("FAILED", rejected.reasonCode(), rejected.retryable());
        }
        if (failure instanceof TimeoutException) return attempt.failure("TIMED_OUT", "TOOL_TIMEOUT");
        if (failure instanceof RejectedExecutionException) {
            metrics.recordPoolRejection(AgentMetrics.PoolRole.SOURCE);
            return attempt.failure("FAILED", "SOURCE_CAPACITY");
        }
        String code = budgetCode(failure);
        if (!code.equals("TOOL_EXECUTION_FAILED")) metrics.recordBudgetRejection(AgentMetrics.Stage.TOOL, code);
        String status = code.equals("CANCELLED") ? "CANCELLED" : code.equals("DEADLINE") ? "TIMED_OUT" : "FAILED";
        return attempt.failure(status, code);
    }

    private AgentToolResult invoke(Attempt attempt) throws Exception {
        long remaining = Math.min(TimeUnit.MILLISECONDS.toNanos(attempt.context.budget()
                .remainingMillis(ExecutionBudget.Purpose.EXECUTION)), attempt.binding.timeout().toNanos());
        long deadline = System.nanoTime() + remaining;
        return calls.call(attempt.context.cancellation(), deadline, local -> {
            try (var child = attempt.context.forTool(attempt.permit, local);
                 var settlement = local.register(attempt.permit::abort)) {
                child.requireActive();
                attempt.dispatched.set(true);
                return attempt.binding.source().invoke(attempt.invocation, child);
            }
        });
    }

    private void validateReceipt(Attempt attempt, AgentToolResult result) {
        if (result == null || !result.runId().equals(attempt.context.identity().runId())
                || !result.invocationId().equals(attempt.invocation.invocationId())
                || !result.toolId().equals(attempt.binding.descriptor().toolId())
                || !result.usage().equals(attempt.usage())
                || !Set.copyOf(result.coverage().subjects().stream().map(SubjectCoverage::subjectRef).toList())
                    .equals(Set.copyOf(attempt.subjects))
                || result.sourceTrace().stream().anyMatch(trace -> !trace.bindingId().equals(attempt.binding.descriptor().bindingId()))) {
            throw reject("FAILED", "INVALID_TOOL_RECEIPT");
        }
        // NB-D03: 复用观测只能由执行器在去重命中时标注，来源自行声明复用视为非法回执。
        if (result.sourceTrace().stream().anyMatch(SourceTrace::reused)) throw reject("FAILED", "SOURCE_REUSE_CLAIMED");
        ProtocolCodec.writeTool(result, attempt.binding.limits());
    }

    private void validateProjection(AgentToolResult raw, ToolProjection projection) {
        Objects.requireNonNull(projection);
        ToolCoverage original = raw.coverage(), projected = projection.coverage();
        if (original.requested() != projected.requested() || original.returned() != projected.returned()
                || projected.modelReturned() > original.modelReturned()
                || !original.complete() && projected.complete()
                || !original.subjects().equals(projected.subjects())) {
            throw reject("FAILED", "INVALID_PROJECTION_COVERAGE");
        }
    }

    private static String catalogCode(IllegalArgumentException failure) {
        String code = failure.getMessage();
        return Set.of("UNKNOWN_WIRE_NAME", "CATALOG_REVISION_MISMATCH", "IDENTITY_SCOPE_MISMATCH", "TOOL_POLICY",
                "SCOPE_DENIED", "MODEL_DATA_CLASS_DENIED", "CALL_POLICY_DENIED").contains(code) ? code : "CATALOG_DENIED";
    }

    private static String budgetCode(Exception failure) {
        String code = failure.getMessage();
        if (code != null && Set.of("MODEL_LIMIT", "TOOL_LIMIT", "REMOTE_LIMIT", "TOKEN_LIMIT", "DEADLINE", "CANCELLED",
                "TOKEN_BOUND_VIOLATION", "TOOL_PLAN_EXHAUSTED").contains(code)) return code;
        return "TOOL_EXECUTION_FAILED";
    }

    private static ToolFailure reject(String status, String code) { return new ToolFailure(status, code); }

    private static final class ToolFailure extends RuntimeException {
        private final String status;
        private final String code;
        private final boolean retryable;
        private ToolFailure(String status, String code) { this(status, code, false); }
        private ToolFailure(String status, String code, boolean retryable) {
            this.status = status; this.code = code; this.retryable = retryable;
        }
    }

    private static final class Attempt {
        private final ToolInvocation invocation;
        private final AgentExecutionContext context;
        private final long started = System.nanoTime();
        private final AtomicBoolean dispatched = new AtomicBoolean();
        private final AtomicBoolean recorded = new AtomicBoolean();
        private ExecutionBudget.ToolPermit permit;
        private ToolBinding binding;
        private List<String> subjects;
        private boolean scopePassed;
        private AgentToolResult early;

        private Attempt(ToolInvocation invocation, AgentExecutionContext context) {
            this.invocation = invocation; this.context = context;
            // 参数尚未获准时只有请求级覆盖，不伪造业务实体；预检通过后替换为真实主体集合。
            this.subjects = List.of(invocation.invocationId());
        }

        private ToolUsage usage() {
            if (permit == null) return new ToolUsage(0, 0, 0, 0);
            var usage = permit.usage();
            return new ToolUsage(usage.remoteRequests(), usage.modelCalls(), usage.chargedTokens(), usage.estimatedAttempts());
        }

        private AgentToolResult failure(String status, String code) {
            return failure(status, code, false);
        }

        private AgentToolResult failure(String status, String code, boolean retryable) {
            if (permit != null) permit.abort();
            return requireDeliverable(failureResult(status, code, retryable));
        }

        private AgentToolResult sourceFailure(AgentToolResult raw) {
            if (raw.status().equals("SCOPE_REJECTED")) return failure(raw.status(), "LATE_SCOPE_REJECTION");
            var safe = failureResult(raw.status(), "SOURCE_REPORTED_FAILURE");
            var traces = raw.sourceTrace().stream().map(trace -> new SourceTrace(trace.traceId(), trace.sourceId(), trace.bindingId(),
                    trace.scopeCheck(), trace.dispatched(), trace.status(), trace.returnedCount(), trace.elapsedMillis(),
                    trace.versionState(), trace.sourceVersion(), trace.partition(), trace.errorCode() == null ? null : "SOURCE_REPORTED_FAILURE")).toList();
            return requireDeliverable(new AgentToolResult(safe.schemaVersion(), safe.runId(), safe.invocationId(), safe.toolId(), safe.status(),
                    safe.modelView(), safe.artifacts(), safe.coverage(), safe.usage(), traces, safe.error()));
        }

        private AgentToolResult requireDeliverable(AgentToolResult result) {
            if (binding != null) {
                try { ProtocolCodec.modelReply(result, binding.limits()); }
                catch (IllegalArgumentException tooLarge) { throw new ToolResultLimitException(); }
            }
            return result;
        }

        private AgentToolResult failureResult(String status, String code) {
            return failureResult(status, code, false);
        }

        private AgentToolResult failureResult(String status, String code, boolean retryable) {
            String toolId = binding == null ? "unresolved" : binding.descriptor().toolId();
            String bindingId = binding == null ? "unresolved" : binding.descriptor().bindingId();
            boolean sent = dispatched.get();
            // 来源调用之后的范围错误不是分发前拒绝，不能重写为 dispatched=false。
            if (status.equals("SCOPE_REJECTED") && sent) { status = "FAILED"; code = "LATE_SCOPE_REJECTION"; }
            String finalStatus = status;
            var coverage = new ToolCoverage(subjects.size(), 0, 0, false, code, subjects.stream()
                    .map(subject -> new SubjectCoverage(subject, finalStatus, false, 0, codeForSubject(finalStatus), null)).toList());
            var trace = new SourceTrace(UUID.randomUUID().toString(), toolId, bindingId,
                    status.equals("SCOPE_REJECTED") ? "REJECTED" : scopePassed ? "PASSED" : "NOT_CHECKED",
                    sent, status, 0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), "UNKNOWN", null, null, code);
            return new AgentToolResult("1.0", context.identity().runId(), invocation.invocationId(), toolId, status,
                    Map.of(), List.of(), coverage, usage(), List.of(trace), new ToolError(code, retryable));
        }

        private static String codeForSubject(String status) { return "TOOL_" + status; }
    }
}
