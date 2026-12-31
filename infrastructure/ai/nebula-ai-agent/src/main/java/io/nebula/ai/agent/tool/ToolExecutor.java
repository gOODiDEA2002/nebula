package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.internal.BoundedCallScope;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.CancellationSignal;
import io.nebula.ai.agent.schema.ProtocolCodec;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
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
    private final ToolEffectStore effects;
    private final Set<String> invocationIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public ToolExecutor(ToolCatalogSnapshot catalog, List<ToolBinding> bindings,
                        AgentToolPolicy policy, SourceExecutionPool pool) {
        this(catalog, bindings, policy, pool, NoopAgentMetrics.INSTANCE, null);
    }

    public ToolExecutor(ToolCatalogSnapshot catalog, List<ToolBinding> bindings,
                        AgentToolPolicy policy, SourceExecutionPool pool, AgentMetrics metrics) {
        this(catalog, bindings, policy, pool, metrics, null);
    }

    public ToolExecutor(ToolCatalogSnapshot catalog, List<ToolBinding> bindings,
                        AgentToolPolicy policy, SourceExecutionPool pool, ToolEffectStore effects) {
        this(catalog, bindings, policy, pool, NoopAgentMetrics.INSTANCE, effects);
    }

    public ToolExecutor(ToolCatalogSnapshot catalog, List<ToolBinding> bindings,
                        AgentToolPolicy policy, SourceExecutionPool pool, AgentMetrics metrics,
                        ToolEffectStore effects) {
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
        if (registered.values().stream().anyMatch(binding -> binding.descriptor().executionMode() == ExecutionMode.CONTROLLED_WRITE)
                && effects == null) throw new IllegalArgumentException("CONTROLLED_WRITE_STORE_REQUIRED");
        this.bindings = Map.copyOf(registered);
        this.effects = effects;
    }

    public AgentToolResult execute(AgentRunView run, ToolInvocation invocation,
                                   Set<String> phaseTools, AgentExecutionContext context) {
        if (writeInvocation(invocation)) throw new IllegalStateException("CONTROLLED_WRITE_OUTCOME_REQUIRED");
        return complete(prepare(run, invocation, phaseTools, context));
    }

    public ToolExecutionOutcome executeOutcome(AgentRunView run, ToolInvocation invocation,
                                               Set<String> phaseTools, AgentExecutionContext context) {
        return completeOutcome(prepare(run, invocation, phaseTools, context));
    }

    /** 整轮按原顺序预留；仅调用方已确认互不依赖的工具才能 parallel=true。 */
    public List<AgentToolResult> executeBatch(AgentRunView run, List<ToolInvocation> invocations,
                                             Set<String> phaseTools, AgentExecutionContext context, boolean parallel) {
        invocations = List.copyOf(invocations);
        if (invocations.isEmpty() || invocations.size() > 128) throw new IllegalArgumentException("TOOL_BATCH_LIMIT");
        if (invocations.stream().anyMatch(this::writeInvocation)) {
            throw new IllegalStateException("CONTROLLED_WRITE_OUTCOME_REQUIRED");
        }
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

    /** 受控写批次必须串行，确保效果顺序与策略接收顺序一致。 */
    public List<ToolExecutionOutcome> executeBatchOutcomes(AgentRunView run, List<ToolInvocation> invocations,
                                                           Set<String> phaseTools, AgentExecutionContext context,
                                                           boolean parallel) {
        invocations = List.copyOf(invocations);
        if (invocations.isEmpty() || invocations.size() > 128) throw new IllegalArgumentException("TOOL_BATCH_LIMIT");
        boolean containsWrite = invocations.stream().anyMatch(this::writeInvocation);
        if (parallel && containsWrite) throw new IllegalArgumentException("CONTROLLED_WRITE_PARALLEL_NOT_SUPPORTED");
        if (!containsWrite) return executeBatch(run, invocations, phaseTools, context, parallel).stream()
                .map(ToolExecutionOutcome::readOnly).toList();
        var attempts = new java.util.ArrayList<Attempt>();
        try {
            for (var invocation : invocations) attempts.add(prepare(run, invocation, phaseTools, context));
            return attempts.stream().map(this::completeOutcome).toList();
        } finally {
            attempts.forEach(attempt -> { if (attempt.permit != null) attempt.permit.abort(); });
        }
    }

    private boolean writeInvocation(ToolInvocation invocation) {
        return catalog.descriptors().stream().anyMatch(descriptor -> descriptor.wireName().equals(invocation.wireName())
                && descriptor.executionMode() == ExecutionMode.CONTROLLED_WRITE);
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
            if (descriptor.executionMode() == ExecutionMode.CONTROLLED_WRITE) {
                if (attempt.subjects.size() != 1) throw reject("DENIED", "CONTROLLED_WRITE_TARGET_REQUIRED");
                attempt.owner = ToolEffectOwnerKey.from(context.identity());
                attempt.inputDigest = io.nebula.ai.agent.schema.ProtocolJson.fingerprint(arguments,
                        io.nebula.ai.agent.schema.ProtocolJson.MAX_PAYLOAD_BYTES);
                String material = String.join("\n", attempt.owner.digest(), invocation.runId(), descriptor.toolId(),
                        attempt.subjects.getFirst());
                attempt.operationId = UUID.nameUUIDFromBytes(material.getBytes(StandardCharsets.UTF_8)).toString();
            }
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

    private ToolExecutionOutcome completeOutcome(Attempt attempt) {
        AgentToolResult result = complete(attempt);
        return new ToolExecutionOutcome(result, settleEffect(attempt, result).map(ToolEffectRecord::reference).orElse(null));
    }

    private static void requireEffectIdentity(ToolEffectIntent intent, ToolEffectRecord record) {
        if (!record.ownerDigest().equals(intent.ownerDigest()) || !record.operationId().equals(intent.operationId())
                || !record.runId().equals(intent.runId()) || !record.toolId().equals(intent.toolId())
                || !record.targetRef().equals(intent.targetRef()) || !record.inputDigest().equals(intent.inputDigest())
                || !record.beforeHash().equals(intent.beforeHash())
                || !record.intendedAfterHash().equals(intent.intendedAfterHash())) {
            throw new IllegalArgumentException("INVALID_EFFECT_RECORD");
        }
    }

    private static void requireEffectIdentity(ToolEffectIntent intent, ToolEffectReference reference) {
        if (!reference.ownerDigest().equals(intent.ownerDigest()) || !reference.operationId().equals(intent.operationId())
                || !reference.runId().equals(intent.runId()) || !reference.toolId().equals(intent.toolId())
                || !reference.targetRef().equals(intent.targetRef()) || !reference.inputDigest().equals(intent.inputDigest())
                || !reference.beforeHash().equals(intent.beforeHash())
                || !reference.intendedAfterHash().equals(intent.intendedAfterHash())) {
            throw new IllegalArgumentException("INVALID_EFFECT_REFERENCE");
        }
    }

    private static void requireEffectProgress(ToolEffectRecord previous, ToolEffectRecord current) {
        if (current.revision() < previous.revision()) throw new IllegalArgumentException("EFFECT_REVISION_ROLLBACK");
        if (current.revision() == previous.revision()) {
            if (!current.equals(previous)) throw new IllegalArgumentException("EFFECT_REVISION_CONFLICT");
            return;
        }
        long steps = current.revision() - previous.revision();
        if (steps < minimumSteps(previous.state(), current.state())) {
            throw new IllegalArgumentException("INVALID_EFFECT_TRANSITION");
        }
    }

    private static long minimumSteps(ToolEffectState from, ToolEffectState to) {
        if (from == to) return from == ToolEffectState.UNKNOWN ? 2 : Long.MAX_VALUE;
        return switch (from) {
            case PREPARED -> to == ToolEffectState.VERIFIED ? 2
                    : Set.of(ToolEffectState.NOT_APPLIED, ToolEffectState.APPLIED, ToolEffectState.UNKNOWN).contains(to)
                    ? 1 : Long.MAX_VALUE;
            case APPLIED -> Set.of(ToolEffectState.VERIFIED, ToolEffectState.UNKNOWN).contains(to)
                    ? 1 : Long.MAX_VALUE;
            case UNKNOWN -> Set.of(ToolEffectState.NOT_APPLIED, ToolEffectState.APPLIED, ToolEffectState.VERIFIED).contains(to)
                    ? 1 : Long.MAX_VALUE;
            case NOT_APPLIED, VERIFIED -> Long.MAX_VALUE;
        };
    }

    private Optional<ToolEffectRecord> settleEffect(Attempt attempt, AgentToolResult result) {
        if (attempt.owner == null || effects == null) return Optional.empty();
        if (attempt.effect == null && attempt.dispatchDecision == null) return Optional.empty();
        long remaining = Math.min(TimeUnit.MILLISECONDS.toNanos(Math.max(1,
                attempt.context.budget().remainingCommitMillis())), attempt.binding.timeout().toNanos());
        long deadline = System.nanoTime() + remaining;
        // 取消会先唤醒调用方。准备结果和是否派发必须一并确认，等待与后续读写共用结算时限。
        CountDownLatch decision = attempt.dispatchDecision;
        if (decision != null && decision.getCount() != 0) {
            try {
                if (!decision.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) return Optional.empty();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        ToolEffectRecord current = attempt.effect;
        if (current == null) return Optional.empty();
        try {
            ToolEffectRecord fallback = current;
            ToolEffectRecord found = calls.call(new CancellationSignal(), deadline,
                    local -> effects.findByOperationId(attempt.owner, attempt.effect.operationId()).orElse(fallback));
            requireEffectIdentity(attempt.effectIntent, found);
            requireEffectProgress(current, found);
            current = found;
        }
        catch (RuntimeException unavailable) { return Optional.of(current); }
        catch (Exception unavailable) { return Optional.of(current); }
        if (current.state() != ToolEffectState.PREPARED || !attempt.effectCreated) return Optional.of(current);
        ToolEffectState next = attempt.dispatched.get() ? ToolEffectState.UNKNOWN : ToolEffectState.NOT_APPLIED;
        String observed = next == ToolEffectState.NOT_APPLIED ? current.beforeHash() : null;
        String reason = result.error() == null ? null : result.error().code();
        try {
            ToolEffectRecord expected = current;
            ToolEffectRecord update = current.transition(next, observed, attempt.context.now().toString(), reason);
            ToolEffectRecord saved = calls.call(new CancellationSignal(), deadline,
                    local -> effects.compareAndSet(attempt.owner, expected, update));
            requireEffectIdentity(attempt.effectIntent, saved);
            if (!saved.equals(update)) throw new IllegalArgumentException("EFFECT_CAS_RESULT_MISMATCH");
            current = saved;
        } catch (RuntimeException conflict) {
            // 保留最后确认的 PREPARED/UNKNOWN 引用；不在失败路径发起无界二次读取。
        } catch (Exception unavailable) {
            // 保留最后确认的 PREPARED/UNKNOWN 引用。
        }
        attempt.effect = current;
        return Optional.of(current);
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
                if (attempt.binding.descriptor().executionMode() == ExecutionMode.CONTROLLED_WRITE) {
                    return invokeControlled(attempt, child);
                }
                attempt.dispatched.set(true);
                return attempt.binding.source().invoke(attempt.invocation, child);
            }
        });
    }

    private AgentToolResult invokeControlled(Attempt attempt, AgentExecutionContext child) throws Exception {
        if (!(attempt.binding.source() instanceof ControlledWriteToolSource source) || effects == null) {
            throw reject("DENIED", "CONTROLLED_WRITE_NOT_CONFIGURED");
        }
        return source.withEffectLease(() -> invokeControlledLeased(attempt, source, child));
    }

    private AgentToolResult invokeControlledLeased(Attempt attempt, ControlledWriteToolSource source,
                                                   AgentExecutionContext child) throws Exception {
        Optional<ToolEffectRecord> found = effects.findByOperationId(attempt.owner, attempt.operationId);
        if (found.isPresent()) {
            if (!found.get().inputDigest().equals(attempt.inputDigest)) {
                throw reject("DENIED", "EFFECT_DIGEST_CONFLICT");
            }
            requireStoredEffect(attempt, found.get());
            attempt.effectIntent = intentFrom(found.get());
            return reuseControlled(attempt, source, found.get(), child);
        }

        ToolEffectPreparation preparation = Objects.requireNonNull(source.prepareEffect(attempt.invocation, child));
        if (!preparation.targetRef().equals(attempt.subjects.getFirst())) {
            throw reject("DENIED", "EFFECT_TARGET_MISMATCH");
        }
        var intent = new ToolEffectIntent("2.0", attempt.owner.digest(), attempt.operationId,
                attempt.invocation.runId(), attempt.binding.descriptor().toolId(), preparation.targetRef(),
                attempt.inputDigest, preparation.beforeHash(), preparation.intendedAfterHash(), preparation.preparedAt());
        attempt.effectIntent = intent;
        var decision = new CountDownLatch(1);
        attempt.dispatchDecision = decision;
        try {
            child.requireActive();
            ToolEffectPrepareResult prepared = Objects.requireNonNull(effects.prepare(attempt.owner, intent));
            requireEffectIdentity(intent, prepared.record());
            if (prepared.created() && (prepared.record().state() != ToolEffectState.PREPARED
                    || prepared.record().revision() != 0 || !prepared.record().equals(intent.prepared()))) {
                throw new IllegalArgumentException("INVALID_EFFECT_PREPARE_RESULT");
            }
            attempt.effect = prepared.record();
            attempt.effectCreated = prepared.created();
            if (prepared.created()) {
                child.requireActive();
                attempt.dispatched.set(true);
            }
        } finally {
            decision.countDown();
        }
        if (!attempt.effectCreated) return reuseControlled(attempt, source, attempt.effect, child);
        ToolExecutionOutcome outcome = Objects.requireNonNull(source.invokePrepared(attempt.invocation,
                attempt.effect, attempt.owner, effects, child));
        return acceptControlledOutcome(attempt, outcome);
    }

    private AgentToolResult reuseControlled(Attempt attempt, ControlledWriteToolSource source,
                                            ToolEffectRecord existing, AgentExecutionContext child) throws Exception {
        if (!existing.inputDigest().equals(attempt.inputDigest)) {
            throw reject("DENIED", "EFFECT_DIGEST_CONFLICT");
        }
        requireStoredEffect(attempt, existing);
        attempt.effect = existing;
        if (!Set.of(ToolEffectState.APPLIED, ToolEffectState.VERIFIED).contains(existing.state())) {
            String code = existing.state() == ToolEffectState.UNKNOWN ? "EFFECT_UNKNOWN" : "EFFECT_NOT_REPLAYABLE";
            throw reject("DENIED", code);
        }
        ToolExecutionOutcome inspected = Objects.requireNonNull(source.inspectEffect(attempt.invocation,
                existing.operationId(), attempt.owner, effects, child));
        return acceptControlledOutcome(attempt, inspected);
    }

    private AgentToolResult acceptControlledOutcome(Attempt attempt, ToolExecutionOutcome outcome) {
        ToolEffectReference reference = Objects.requireNonNull(outcome.effect());
        requireEffectIdentity(attempt.effectIntent, reference);
        requireSameEffect(attempt.effect, reference);
        ToolEffectRecord persisted = effects.findByOperationId(attempt.owner, attempt.effect.operationId())
                .orElseThrow(() -> new IllegalArgumentException("EFFECT_RECORD_MISSING"));
        requireEffectIdentity(attempt.effectIntent, persisted);
        requireStoredEffect(attempt, persisted);
        requireEffectProgress(attempt.effect, persisted);
        if (!persisted.reference().equals(reference)) throw new IllegalArgumentException("EFFECT_REFERENCE_MISMATCH");
        attempt.effect = persisted;
        return outcome.result();
    }

    private static void requireSameEffect(ToolEffectRecord expected, ToolEffectReference actual) {
        if (!expected.ownerDigest().equals(actual.ownerDigest()) || !expected.operationId().equals(actual.operationId())
                || !expected.runId().equals(actual.runId()) || !expected.toolId().equals(actual.toolId())
                || !expected.targetRef().equals(actual.targetRef()) || !expected.inputDigest().equals(actual.inputDigest())
                || !expected.beforeHash().equals(actual.beforeHash())
                || !expected.intendedAfterHash().equals(actual.intendedAfterHash())) {
            throw new IllegalArgumentException("EFFECT_REFERENCE_MISMATCH");
        }
    }

    private static void requireStoredEffect(Attempt attempt, ToolEffectRecord record) {
        if (!record.ownerDigest().equals(attempt.owner.digest()) || !record.operationId().equals(attempt.operationId)
                || !record.runId().equals(attempt.invocation.runId())
                || !record.toolId().equals(attempt.binding.descriptor().toolId())
                || !record.targetRef().equals(attempt.subjects.getFirst())
                || !record.inputDigest().equals(attempt.inputDigest)) {
            throw new IllegalArgumentException("INVALID_EFFECT_RECORD");
        }
    }

    private static ToolEffectIntent intentFrom(ToolEffectRecord record) {
        return new ToolEffectIntent(record.schemaVersion(), record.ownerDigest(), record.operationId(), record.runId(),
                record.toolId(), record.targetRef(), record.inputDigest(), record.beforeHash(),
                record.intendedAfterHash(), record.updatedAt());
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
        private ToolEffectOwnerKey owner;
        private volatile CountDownLatch dispatchDecision;
        private volatile ToolEffectRecord effect;
        private ToolEffectIntent effectIntent;
        private String operationId;
        private String inputDigest;
        private volatile boolean effectCreated;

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
