package io.nebula.ai.spring.agent;

import io.micrometer.observation.ObservationRegistry;
import io.nebula.ai.agent.api.*;
import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.context.AgentModelExecutor;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.event.RunEventChannel;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.internal.BoundedRunStore;
import io.nebula.ai.agent.internal.SnapshotCapacity;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.tool.ExecutionMode;
import io.nebula.ai.agent.tool.ToolEffectStore;

/** 唯一 SDK 驱动入口；业务策略不执行外部调用，持久确认先于结果返回。 */
@Slf4j
public final class SpringAiAgentRuntime implements AgentRuntime {
    private final AgentTaskResolver resolver;
    private final AgentModelExecutor models;
    private final AgentRunStore store;
    private final SourceExecutionPool sources;
    private final AgentEventSink sink;
    private final BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit;
    private final int eventCapacity;
    private final Duration eventDrain;
    private final AgentMetrics metrics;
    private final ToolEffectStore effects;

    public SpringAiAgentRuntime(AgentTaskResolver resolver, AgentModelExecutor models, AgentRunStore store,
                               SourceExecutionPool sources, AgentEventSink sink,
                               BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit,
                               int eventCapacity, Duration eventDrain) {
        this(resolver, models, store, sources, sink, deliveryAudit, eventCapacity, eventDrain, NoopAgentMetrics.INSTANCE, null);
    }

    public SpringAiAgentRuntime(AgentTaskResolver resolver, AgentModelExecutor models, AgentRunStore store,
                               SourceExecutionPool sources, AgentEventSink sink,
                               BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit,
                               int eventCapacity, Duration eventDrain, AgentMetrics metrics) {
        this(resolver, models, store, sources, sink, deliveryAudit, eventCapacity, eventDrain, metrics, null);
    }

    public SpringAiAgentRuntime(AgentTaskResolver resolver, AgentModelExecutor models, AgentRunStore store,
                               SourceExecutionPool sources, AgentEventSink sink,
                               BiConsumer<AgentEvent, RunEventChannel.Delivery> deliveryAudit,
                               int eventCapacity, Duration eventDrain, AgentMetrics metrics, ToolEffectStore effects) {
        this.resolver = Objects.requireNonNull(resolver); this.models = Objects.requireNonNull(models);
        this.metrics = Objects.requireNonNull(metrics);
        this.effects = effects;
        this.sources = Objects.requireNonNull(sources);
        this.store = new BoundedRunStore(Objects.requireNonNull(store), sources);
        this.sink = Objects.requireNonNull(sink); this.deliveryAudit = Objects.requireNonNull(deliveryAudit);
        this.eventDrain = Objects.requireNonNull(eventDrain);
        if (eventCapacity < 1 || eventCapacity > 1024 || eventDrain.isNegative() || eventDrain.compareTo(Duration.ofSeconds(5)) > 0) {
            throw new IllegalArgumentException("INVALID_RUNTIME_RESOURCES");
        }
        this.eventCapacity = eventCapacity;
    }

    @Override public AgentRunResult execute(AgentRunRequest request, AgentExecutionContext context) {
        Objects.requireNonNull(request); Objects.requireNonNull(context);
        long started = System.nanoTime();
        try {
            var result = run(request, context);
            metrics.recordRun(result.snapshot().status(), result.reused(), System.nanoTime() - started);
            return result;
        } catch (AgentStorageException unconfirmed) {
            metrics.recordRun("UNCONFIRMED", false, System.nanoTime() - started);
            log.error("agent run {} storage confirmation failed", context.identity().runId());
            throw unconfirmed;
        } catch (RuntimeException rejected) {
            metrics.recordRun("REJECTED", false, System.nanoTime() - started);
            throw rejected;
        }
    }

    private AgentRunResult run(AgentRunRequest request, AgentExecutionContext context) {
        if (!request.runId().equals(context.identity().runId()) || context.hasToolPermit()) throw new IllegalArgumentException("RUN_IDENTITY_MISMATCH");
        ProtocolCodec.write(request);
        var binding = Objects.requireNonNull(resolver.resolve(request, context));
        binding.inputSchema().requireValid(request.input());
        var update = Objects.requireNonNull(binding.initializer().apply(request, context));
        binding.validateUpdate(request.runId(), update);
        update.artifacts().forEach(artifact -> validateBusinessArtifact(binding, artifact));
        var initial = initial(request, context, binding, update);
        BeginRunResult begun;
        try { begun = Objects.requireNonNull(store.begin(request, initial, context)); }
        catch (RuntimeException failure) { throw new AgentStorageException("BEGIN_UNCONFIRMED", failure); }
        var saved = begun.snapshot();
        if (begun.status() == BeginRunResult.Status.EXISTING) {
            requireSameMessage(request, saved.request());
            if (!terminal(saved)) throw new AgentStorageException("RUN_ALREADY_ACTIVE");
            validateStored(saved, resolver.resolveSnapshot(saved, context));
            return new AgentRunResult(saved, true);
        }
        if (!ProtocolCodec.fingerprint(initial).equals(ProtocolCodec.fingerprint(saved))) throw new AgentStorageException("BEGIN_ACK_MISMATCH");
        try (var events = new RunEventChannel(request.runId(), eventCapacity, sink::accept, deliveryAudit)) {
            var run = new AgentRunSession(binding, context, store, sources, events, saved, metrics, effects);
            var model = new GatewayChatModel(models, context, binding.model(), run::purpose);
            try {
                ChatClient.builder(model, ObservationRegistry.NOOP, null, null, new GovernedToolCallingAdvisor.Builder(run))
                        .defaultOptions(ToolCallingChatOptions.builder().build().mutate()).build()
                        .prompt("Run the registered task.").call().chatResponse();
                if (!terminal(run.confirmed())) throw new IllegalStateException("INVALID_MODEL_RESPONSE");
            } catch (AgentRunSession.Finished completed) {
                if (!terminal(run.confirmed())) throw new IllegalStateException("UNCOMMITTED_TERMINAL");
            } catch (AgentStorageException storage) {
                throw storage;
            } catch (RuntimeException failure) {
                run.stop(failure);
            } finally {
                try { events.awaitIdle(Duration.ofMillis(Math.min(eventDrain.toMillis(), context.budget().remainingCommitMillis()))); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                catch (RuntimeException deliveryTimeout) { /* 已提交快照仍是权威结果；通道记录丢失与失败。 */ }
            }
            return new AgentRunResult(run.confirmed(), false);
        }
    }

    private AgentRunSnapshot initial(AgentRunRequest request, AgentExecutionContext context, AgentTaskBinding binding, TaskUpdate update) {
        context.budget().requireCommitTime();
        long remaining = context.budget().remainingCommitMillis();
        if (binding.leaseDuration().toMillis() < remaining) throw new IllegalArgumentException("LEASE_SHORTER_THAN_RUN");
        String snapshotVersion = binding.tools().stream().anyMatch(tool ->
                tool.descriptor().executionMode() == ExecutionMode.CONTROLLED_WRITE) ? "2.0" : "1.0";
        var snapshot = new AgentRunSnapshot(snapshotVersion, request.runId(), 0, "CREATED", request, binding.version(),
                binding.tools().stream().map(tool -> tool.descriptor()).toList(),
                new AgentBudgetSnapshot(context.budget().limits(), context.budget().deadlines(), context.budget().snapshot(), 0, binding.maxRepairs()),
                binding.initialPhase(), update.state(), update.artifacts(), update.entities(),
                context.now().plus(binding.leaseDuration()).toString(), context.now().plusMillis(remaining).toString(), 0, null);
        ProtocolCodec.write(snapshot);
        SnapshotCapacity.requireClosable(snapshot, context);
        return snapshot;
    }

    static boolean terminal(AgentRunSnapshot snapshot) { return !Set.of("CREATED", "RUNNING").contains(snapshot.status()); }

    static void validateBusinessArtifact(AgentTaskBinding binding, io.nebula.ai.agent.artifact.Artifact artifact) {
        if (RuntimeArtifacts.reserved(artifact)) throw new IllegalArgumentException("RESERVED_ARTIFACT_TYPE");
        binding.validateArtifact(artifact);
    }

    private void validateStored(AgentRunSnapshot snapshot, AgentTaskBinding binding) {
        ProtocolCodec.write(snapshot);
        if (!snapshot.policy().equals(binding.version()) || !snapshot.catalog().equals(binding.tools().stream().map(tool -> tool.descriptor()).toList())) {
            throw new AgentStorageException("STORED_VERSION_MISMATCH");
        }
        binding.inputSchema().requireValid(snapshot.request().input());
        binding.stateSchema().requireValid(snapshot.state());
        snapshot.artifacts().forEach(artifact -> {
            if (RuntimeArtifacts.reserved(artifact)) RuntimeArtifacts.validate(artifact, snapshot.runId(), binding.tools(), value -> validateBusinessArtifact(binding, value));
            else validateBusinessArtifact(binding, artifact);
        });
    }

    private void requireSameMessage(AgentRunRequest request, AgentRunRequest saved) {
        if (!request.sessionId().equals(saved.sessionId()) || !request.messageId().equals(saved.messageId()) || !request.inputHash().equals(saved.inputHash())
                || !request.taskDefinitionId().equals(saved.taskDefinitionId()) || !request.taskDefinitionVersion().equals(saved.taskDefinitionVersion())) {
            throw new AgentStorageException("IDEMPOTENCY_CONFLICT");
        }
    }
}
