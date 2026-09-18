package io.nebula.ai.agent.recovery;

import io.nebula.ai.agent.api.*;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.event.RunEventChannel;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.internal.StorageCallScope;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import java.time.Duration;
import java.util.Objects;
import java.util.function.BiConsumer;
import static io.nebula.ai.agent.internal.ProtocolValues.id;
import static io.nebula.ai.agent.model.RecoveryResult.Outcome.*;

/** 只结束持久过期运行；依赖中没有模型、工具执行器或可接管的 SDK 会话。 */
public final class DefaultAgentRunRecovery implements AgentRunRecovery {
    private final AgentRecoveryStore store;
    private final AgentRecoveryPolicyResolver policies;
    private final StorageCallScope calls;
    private final AgentEventSink events;
    private final BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit;
    private final Duration eventDrain;
    private final AgentMetrics metrics;

    public DefaultAgentRunRecovery(AgentRecoveryStore store, AgentRecoveryPolicyResolver policies, SourceExecutionPool resources,
                                  AgentEventSink events, BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit, Duration eventDrain) {
        this(store, policies, resources, events, deliveryAudit, eventDrain, NoopAgentMetrics.INSTANCE);
    }

    public DefaultAgentRunRecovery(AgentRecoveryStore store, AgentRecoveryPolicyResolver policies, SourceExecutionPool resources,
                                  AgentEventSink events, BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit, Duration eventDrain,
                                  AgentMetrics metrics) {
        this.store = Objects.requireNonNull(store); this.policies = Objects.requireNonNull(policies);
        calls = new StorageCallScope(resources); this.events = Objects.requireNonNull(events);
        this.deliveryAudit = Objects.requireNonNull(deliveryAudit); this.eventDrain = Objects.requireNonNull(eventDrain);
        this.metrics = Objects.requireNonNull(metrics);
        if (eventDrain.isNegative() || eventDrain.compareTo(Duration.ofSeconds(5)) > 0) throw new IllegalArgumentException("INVALID_EVENT_DRAIN");
    }

    @Override public RecoveryResult markExpired(String runId, long expectedRevision, AgentExecutionContext context) {
        id(runId); Objects.requireNonNull(context);
        if (!runId.equals(context.identity().runId()) || context.hasToolPermit()) throw new IllegalArgumentException("RECOVERY_IDENTITY_MISMATCH");
        if (expectedRevision < 0 || expectedRevision > EventPosition.MAX_REVISION) throw new IllegalArgumentException("INVALID_REVISION");
        long started = System.nanoTime();
        var expiredActive = new boolean[1];
        try {
            var result = finish(runId, expectedRevision, context, expiredActive);
            metrics.recordRecovery(result.outcome().name(), expiredActive[0] && result.outcome() != FINALIZED, System.nanoTime() - started);
            return result;
        } catch (AgentStorageException unconfirmed) {
            metrics.recordRecovery("UNCONFIRMED", expiredActive[0], System.nanoTime() - started);
            throw unconfirmed;
        }
    }

    private RecoveryResult finish(String runId, long expectedRevision, AgentExecutionContext context, boolean[] expiredActive) {
        var before = load(runId, context);
        if (!before.active()) return result(NOOP, before);
        expiredActive[0] = before.expired();
        if (before.snapshot().revision() != expectedRevision) return result(CONFLICT, before);
        if (!before.expired()) return result(NOOP, before);
        var decision = decide(before);
        var expected = terminal(before.snapshot(), decision);
        var event = RunEventChannel.committedEvent(runId, expected.revision(), expected.status());
        RuntimeException uncertain = null;
        try { calls.call(context, () -> store.commitExpired(before, decision, event, context)); }
        catch (RuntimeException failure) { uncertain = failure; }
        try {
            var after = load(runId, context);
            var savedEvent = calls.call(context, () -> store.committedEvent(runId, context));
            if (ProtocolCodec.fingerprint(expected).equals(ProtocolCodec.fingerprint(after.snapshot())) && event.equals(savedEvent)) {
                publish(savedEvent, context);
                return new RecoveryResult(after.snapshot().schemaVersion(), FINALIZED, runId, after.snapshot().revision(), after.snapshot());
            }
            if (uncertain == null) return result(CONFLICT, after);
        } catch (RuntimeException readFailure) {
            if (uncertain == null) uncertain = readFailure;
        }
        throw new AgentStorageException("RECOVERY_COMMIT_UNCONFIRMED", uncertain);
    }

    private RecoveryView load(String runId, AgentExecutionContext context) {
        var view = Objects.requireNonNull(calls.call(context, () -> store.loadForRecovery(runId, context)));
        if (!runId.equals(view.snapshot().runId())) throw new IllegalArgumentException("RECOVERY_RUN_MISMATCH");
        ProtocolCodec.write(view);
        return view;
    }

    private RecoveryDecision decide(RecoveryView before) {
        var policy = Objects.requireNonNull(policies.resolve(before.snapshot().policy()));
        if (policy.isEmpty()) return new RecoveryDecision("FAILED", "POLICY_VERSION_UNAVAILABLE");
        try {
            var decision = Objects.requireNonNull(policy.get().finish(before));
            if (decision.status().equals("PARTIAL") && before.snapshot().artifacts().stream().allMatch(RuntimeArtifacts::reserved)) {
                return new RecoveryDecision("FAILED", "RECOVERY_ARTIFACT_REQUIRED");
            }
            return decision;
        } catch (RuntimeException invalidOriginal) {
            return new RecoveryDecision("FAILED", "RECOVERY_POLICY_INVALID");
        }
    }

    private AgentRunSnapshot terminal(AgentRunSnapshot before, RecoveryDecision decision) {
        long revision = Math.addExact(before.revision(), 1);
        var snapshot = new AgentRunSnapshot(before.schemaVersion(), before.runId(), revision, decision.status(), before.request(), before.policy(),
                before.catalog(), before.budget(), before.phase(), before.state(), before.artifacts(), before.entities(),
                before.leaseUntil(), before.runDeadline(), revision * EventPosition.SEQUENCE_BLOCK, decision.reasonCode());
        ProtocolCodec.write(snapshot);
        return snapshot;
    }

    private RecoveryResult result(RecoveryResult.Outcome outcome, RecoveryView view) {
        return new RecoveryResult(view.snapshot().schemaVersion(), outcome, view.snapshot().runId(), view.snapshot().revision(), null);
    }

    private void publish(AgentEvent event, AgentExecutionContext context) {
        try (var channel = new RunEventChannel(event.runId(), 1, events::accept, deliveryAudit)) {
            channel.restoreAndReplay(event);
            try { channel.awaitIdle(Duration.ofMillis(Math.min(eventDrain.toMillis(), context.budget().remainingCommitMillis()))); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            catch (RuntimeException deliveryTimeout) { /* 已确认持久结果仍可读，不能因此重复收尾。 */ }
        }
    }
}
