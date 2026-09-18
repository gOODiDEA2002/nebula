package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.artifact.EntityRef;
import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.event.RunEventChannel;
import io.nebula.ai.agent.internal.RunCommitter;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.internal.SnapshotCapacity;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/** 每次 execute 独占的串行状态；只有 SDK 回调推进轮次。 */
@Slf4j
final class AgentRunSession {
    private final AgentTaskBinding binding;
    private final AgentExecutionContext context;
    private final RunCommitter committer;
    private final ToolCatalogSnapshot catalog;
    private final ToolExecutor executor;
    private final RunEventChannel events;
    private final AgentHistory history = new AgentHistory();
    private Map<String, Object> state;
    private List<Artifact> artifacts;
    private List<EntityRef> entities;
    private String phase;
    private TaskAssessment assessment;
    private int repairs;
    private boolean again;
    private boolean rejectedFinalizationToolCall;
    private String lastHintedPhase;
    private List<String> rejectionReasons = List.of();

    AgentRunSession(AgentTaskBinding binding, AgentExecutionContext context, AgentRunStore store,
                    SourceExecutionPool sources, RunEventChannel events, AgentRunSnapshot initial, AgentMetrics metrics,
                    ToolEffectStore effects) {
        this.binding = binding; this.context = context; this.events = events;
        committer = new RunCommitter(store, context, events, initial, metrics);
        catalog = new ToolCatalogSnapshot(context.identity(), binding.version().catalogRevision(), initial.catalog());
        executor = new ToolExecutor(catalog, binding.tools(), binding.toolPolicy(), sources, metrics, effects);
        state = initial.state(); artifacts = initial.artifacts(); entities = initial.entities(); phase = initial.phase();
    }

    AgentRunSnapshot confirmed() { return committer.confirmed(); }
    boolean again() { return again; }
    ExecutionBudget.Purpose purpose() {
        return assessment != null && assessment.decision().equals("FINALIZE")
                ? ExecutionBudget.Purpose.FINALIZATION : ExecutionBudget.Purpose.EXECUTION;
    }

    Prompt before() {
        if (SpringAiAgentRuntime.terminal(confirmed())) throw new Finished();
        if (context.cancellation().isCancelled()) throw new CancellationException();
        assessment = Objects.requireNonNull(binding.policy().assess(view()));
        ProtocolCodec.write(assessment);
        assessment.requireAuthority(new HashSet<>(catalog.descriptors().stream().map(ToolCatalogSnapshot.Descriptor::toolId).toList()));
        phase = assessment.phase();
        hintPhase(phase);
        if (assessment.decision().equals("CLARIFY")) {
            SpringAiAgentRuntime.validateBusinessArtifact(binding, assessment.clarification());
            commit("CLARIFIED", null, merge(artifacts, List.of(assessment.clarification())));
            throw new Finished();
        }
        if (assessment.decision().equals("FAIL")) {
            finish(StopReason.TASK_FAILED);
            throw new Finished();
        }
        context.budget().requireCurrentResult(purpose());
        var base = GatewayChatModel.toSdk(List.copyOf(binding.prompts().messages(view(), assessment)));
        if (base.isEmpty() || base.stream().anyMatch(message -> !(message instanceof SystemMessage || message instanceof UserMessage))) {
            throw new IllegalArgumentException("INVALID_PROMPT_BASE");
        }
        var messages = new ArrayList<>(base); messages.addAll(history.project(binding.model().historyRetainedRounds()));
        var options = ToolCallingChatOptions.builder().model(binding.model().model()).maxTokens(binding.model().maxOutputTokens())
                .toolCallbacks(assessment.allowedToolIds().stream().map(this::callback).toList()).build();
        events.hint("MODEL_TURN");
        return new Prompt(messages, options);
    }

    private ToolCallback callback(String toolId) {
        var descriptor = catalog.descriptor(toolId);
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() {
                Object description = descriptor.inputSchema().get("description");
                return ToolDefinition.builder().name(descriptor.wireName())
                        .description(description instanceof String text && !text.isBlank() ? text : descriptor.toolId())
                        .inputSchema(ProtocolJson.write(descriptor.inputSchema())).build();
            }
            @Override public String call(String input) { throw new IllegalStateException("RAW_TOOL_BYPASS"); }
        };
    }

    void after(ChatResponse response) {
        if (context.cancellation().isCancelled()) throw new CancellationException();
        context.budget().requireCurrentResult(purpose());
        if (response == null || response.getResults().size() != 1 || response.getResult().getOutput() == null) {
            throw new IllegalArgumentException("INVALID_MODEL_RESPONSE");
        }
        again = false;
        rejectedFinalizationToolCall = false;
        if (response.hasToolCalls()) {
            if (assessment.decision().equals("FINALIZE")) {
                rejectedFinalizationToolCall = true;
                log.warn("agent run {} response rejected, failureSite={}, reason={}, phase={}, decision={}, models={}, tools={}, remote={}",
                        context.identity().runId(), FailureSite.FINALIZE_TOOL_CALL, "FINALIZE_TOOL_CALL", phase, assessment.decision(),
                        context.budget().snapshot().models(), context.budget().snapshot().tools(), context.budget().snapshot().remote());
                reject(List.of("FINALIZE_TOOL_CALL"));
                return;
            }
            var calls = response.getResult().getOutput().getToolCalls();
            if (calls.size() > 128 || calls.stream().map(AssistantMessage.ToolCall::id).distinct().count() != calls.size()) {
                throw new IllegalArgumentException("INVALID_MODEL_RESPONSE");
            }
            again = true;
            return;
        }
        ValidatedProposal proposal;
        try { proposal = binding.proposal().parse(response.getResult().getOutput().getText()); }
        catch (IllegalArgumentException invalid) { reject(List.of("INVALID_PROPOSAL_STRUCTURE")); return; }
        var decision = Objects.requireNonNull(binding.policy().finalizeResult(view(), proposal));
        ProtocolCodec.write(decision);
        if (decision.outcome().equals("REJECTED")) { reject(decision.reasons()); return; }
        decision.artifacts().forEach(artifact -> SpringAiAgentRuntime.validateBusinessArtifact(binding, artifact));
        var completedArtifacts = merge(merge(artifacts, decision.artifacts()), List.of(RuntimeArtifacts.decision("FINALIZATION", decision, context)));
        commit(decision.outcome().equals("COMPLETE") ? "COMPLETED" : "PARTIAL", null, completedArtifacts);
    }

    private void reject(List<String> reasons) {
        rejectionReasons = List.copyOf(reasons);
        boolean canRepair = repairs < binding.maxRepairs();
        if (canRepair) repairs++;
        var nextArtifacts = merge(artifacts, List.of(RuntimeArtifacts.rejection(reasons, repairs, context)));
        commit("RUNNING", "PROPOSAL_REJECTED", nextArtifacts);
        if (!canRepair) { finish(StopReason.REPAIR_LIMIT); return; }
        again = true;
    }

    List<Message> tools(Prompt prompt, ChatResponse response) {
        if (!again || SpringAiAgentRuntime.terminal(confirmed())) throw new IllegalStateException("TOOL_LOOP_STATE");
        var output = response.getResult().getOutput();
        var round = new ArrayList<Message>(); round.add(output);
        if (!response.hasToolCalls() || rejectedFinalizationToolCall) {
            var repair = new UserMessage("The proposal was rejected. Return a corrected proposal using only accepted evidence. Reason codes: "
                    + String.join(",", rejectionReasons));
            if (rejectedFinalizationToolCall) {
                history.repairFinalizationToolCall(repair, rejectionReasons);
                round.clear();
            } else history.repair(output, repair, rejectionReasons);
            round.add(repair);
            rejectedFinalizationToolCall = false;
        } else {
            executeTools(output, round);
        }
        var instructions = new ArrayList<>(prompt.getInstructions()); instructions.addAll(round);
        return List.copyOf(instructions);
    }

    private void executeTools(AssistantMessage output, List<Message> round) {
        var invocations = output.getToolCalls().stream().map(call -> new ToolInvocation(context.identity().runId(), call.id(),
                call.name(), catalog.revision(), call.arguments())).toList();
        var limits = output.getToolCalls().stream().map(call -> binding.tools().stream()
                .filter(tool -> tool.descriptor().wireName().equals(call.name())).findFirst().map(ToolBinding::limits)
                .orElseGet(() -> RuntimeArtifacts.limits("unresolved", binding.tools()))).toList();
        int effectReferences = (int) output.getToolCalls().stream().filter(call -> binding.tools().stream()
                .anyMatch(tool -> tool.descriptor().wireName().equals(call.name())
                        && tool.descriptor().executionMode() == ExecutionMode.CONTROLLED_WRITE)).count();
        try {
            SnapshotCapacity.requireReceipts(view().snapshot(), limits, effectReferences, context);
        } catch (SnapshotCapacity.CapacityException capacity) {
            // 模型已提出这些调用，容量拒绝仍计提议数；没有源请求，也不会再次进入执行器扣账。
            for (var ignored : invocations) context.budget().proposal().close();
            throw capacity;
        }
        events.hint("TOOL_BATCH_STARTED");
        var outcomes = executor.executeBatchOutcomes(view(), invocations, Set.copyOf(assessment.allowedToolIds()), context, binding.parallelTools());
        var results = outcomes.stream().map(ToolExecutionOutcome::result).toList();
        events.hint("TOOL_BATCH_RETURNED");
        var replies = new ArrayList<ToolResponseMessage.ToolResponse>();
        // 一批调用可能已经全部发生；策略拒绝其中一项不能丢掉后续调用的收据。
        var receipts = new ArrayList<Artifact>();
        for (var outcome : outcomes) {
            var result = outcome.result();
            result.artifacts().forEach(artifact -> SpringAiAgentRuntime.validateBusinessArtifact(binding, artifact));
            receipts.add(RuntimeArtifacts.tool(result, binding.tools(), context));
            if (outcome.effect() != null) receipts.add(RuntimeArtifacts.effect(outcome.effect(), context));
        }
        var withReceipts = merge(artifacts, receipts);
        SnapshotCapacity.requireClosable(capture(confirmed().revision(), "RUNNING", state, withReceipts, entities, null), context);
        artifacts = withReceipts;
        boolean accepted = true;
        for (int index = 0; index < results.size(); index++) {
            var outcome = outcomes.get(index);
            var result = outcome.result();
            // 实际失败收据先保留；取消/总截止之后不再把返回值接受为业务事实。
            if (outcome.effect() != null || !context.cancellation().isCancelled()
                    && context.budget().remainingMillis(ExecutionBudget.Purpose.EXECUTION) > 0) accept(outcome);
            else accepted = false;
            var call = output.getToolCalls().get(index);
            replies.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                    ProtocolCodec.modelReply(result, RuntimeArtifacts.limits(result.toolId(), binding.tools()))));
        }
        var message = ToolResponseMessage.builder().responses(replies).build();
        history.tools(output, message, results); round.add(message);
        if (accepted && !context.cancellation().isCancelled()
                && context.budget().remainingMillis(ExecutionBudget.Purpose.EXECUTION) > 0) events.hint("TOOL_BATCH_ACCEPTED");
        commit("RUNNING", null);
        if (context.cancellation().isCancelled()) { finish(StopReason.CANCELLED); throw new Finished(); }
    }

    private void accept(ToolExecutionOutcome outcome) {
        var update = Objects.requireNonNull(binding.policy().acceptToolOutcome(view(), outcome));
        if (!update.runId().equals(context.identity().runId())) throw new IllegalArgumentException("INVALID_TASK_UPDATE");
        ProtocolCodec.write(update);
        binding.stateSchema().requireValid(update.state());
        for (var artifact : update.artifacts()) {
            if (RuntimeArtifacts.reserved(artifact)) {
                if (!artifacts.contains(artifact)) throw new IllegalArgumentException("RESERVED_ARTIFACT_TYPE");
            } else SpringAiAgentRuntime.validateBusinessArtifact(binding, artifact);
        }
        var merged = merge(artifacts, update.artifacts());
        // 校验完整候选快照后一次替换，避免状态成功而制品索引失败的半更新。
        var candidate = capture(confirmed().revision(), "RUNNING", update.state(), merged, update.entities(), null);
        ProtocolCodec.write(candidate);
        SnapshotCapacity.requireClosable(candidate, context);
        state = candidate.state(); artifacts = candidate.artifacts(); entities = candidate.entities();
    }

    void stop(RuntimeException failure) {
        if (SpringAiAgentRuntime.terminal(confirmed())) return;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AgentStorageException storage) throw storage;
        }
        StopReason reason = reason(failure);
        // 只记录受控原因和异常类别；供应商异常正文可能包含提示、响应或凭据。
        logFailureSite(classifyFailureSite(failure), reason.name(), failure.getClass().getSimpleName());
        finish(reason);
    }

    private void hintPhase(String current) {
        if (Objects.equals(lastHintedPhase, current) || current == null || !current.matches("[A-Z_]{1,64}")) return;
        events.hint("PHASE_" + current);
        lastHintedPhase = current;
    }

    private FailureSite classifyFailureSite(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if ("TOOL_AUTHORITY".equals(cause.getMessage()) || "INVALID_PHASE_AUTHORITY".equals(cause.getMessage())
                    || "INVALID_PHASE_OR_AUTHORITY".equals(cause.getMessage())) {
                return FailureSite.INVALID_PHASE_AUTHORITY;
            }
        }
        return FailureSite.UNCLASSIFIED;
    }

    private void logFailureSite(FailureSite site, String reason, String failureType) {
        var counters = context.budget().snapshot();
        log.error("agent run {} stopped, reason={}, failureSite={}, phase={}, decision={}, models={}, tools={}, remote={}, failureType={}",
                context.identity().runId(), reason, site, phase, assessment == null ? null : assessment.decision(),
                counters.models(), counters.tools(), counters.remote(), failureType);
    }

    private enum FailureSite { FINALIZE_TOOL_CALL, INVALID_PHASE_AUTHORITY, UNCLASSIFIED }

    private StopReason reason(Throwable failure) {
        if (context.cancellation().isCancelled() || Thread.currentThread().isInterrupted()) return StopReason.CANCELLED;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CancellationException || cause instanceof InterruptedException) return StopReason.CANCELLED;
            if (cause instanceof TimeoutException) return StopReason.DEADLINE;
            if (cause instanceof ToolResultLimitException) return StopReason.TOOL_RESPONSE_LIMIT;
            if (SnapshotCapacity.isCapacityFailure(cause)) return StopReason.SNAPSHOT_LIMIT;
            if (cause.getMessage() != null) {
                try { return StopReason.valueOf(cause.getMessage()); }
                catch (IllegalArgumentException unknown) { /* 不将第三方异常文本写入状态或模型。 */ }
            }
        }
        return StopReason.TASK_FAILED;
    }

    private void finish(StopReason reason) {
        TerminalDecision decision;
        try {
            decision = Objects.requireNonNull(binding.policy().finishWithAvailableResult(view(), reason));
            ProtocolCodec.write(decision);
            decision.artifacts().forEach(artifact -> SpringAiAgentRuntime.validateBusinessArtifact(binding, artifact));
            if (reason != StopReason.CANCELLED && decision.outcome().equals("CANCELLED")) throw new IllegalArgumentException("INVALID_TERMINAL_DECISION");
        } catch (RuntimeException invalidPolicy) {
            log.error("agent run {} terminal decision rejected, reason={}, failureType={}",
                    context.identity().runId(), reason, invalidPolicy.getClass().getSimpleName());
            decision = new TerminalDecision("1.0", reason == StopReason.CANCELLED ? "CANCELLED" : "FAILED",
                    SnapshotCapacity.isCapacityFailure(invalidPolicy) ? "SNAPSHOT_LIMIT" : "INVALID_TERMINAL_DECISION", List.of(), List.of());
        }
        if (reason == StopReason.CANCELLED && !decision.outcome().equals("CANCELLED")) {
            decision = new TerminalDecision("1.0", "CANCELLED", "CANCELLED", decision.artifacts(), decision.requirementResults());
        }
        try {
            commitDecision(decision);
        } catch (IllegalArgumentException capacity) {
            if (!SnapshotCapacity.isCapacityFailure(capacity)) throw capacity;
            // 接收阶段始终保留此最小收尾空间；不删已接受事实，也不再次调用策略或模型。
            commitDecision(new TerminalDecision("1.0", reason == StopReason.CANCELLED ? "CANCELLED" : "FAILED",
                    "SNAPSHOT_LIMIT", List.of(), List.of()));
        }
        again = false;
    }

    private void commitDecision(TerminalDecision decision) {
        var finalArtifacts = merge(merge(artifacts, decision.artifacts()), List.of(RuntimeArtifacts.decision("TERMINAL", decision, context)));
        commit(decision.outcome(), decision.reasonCode(), finalArtifacts);
    }

    private AgentRunView view() { return new AgentRunView(capture(confirmed().revision(), confirmed().status(), state, artifacts, entities, confirmed().reasonCode())); }

    private void commit(String status, String reason) {
        commit(status, reason, artifacts);
    }

    private void commit(String status, String reason, List<Artifact> nextArtifacts) {
        var snapshot = capture(confirmed().revision() + 1, status, state, nextArtifacts, entities, reason);
        ProtocolCodec.write(snapshot);
        if (status.equals("RUNNING")) SnapshotCapacity.requireClosable(snapshot, context);
        committer.commit(snapshot);
        artifacts = snapshot.artifacts();
    }

    private AgentRunSnapshot capture(long revision, String status, Map<String, Object> nextState, List<Artifact> nextArtifacts,
                                     List<EntityRef> nextEntities, String reason) {
        var previous = confirmed();
        return new AgentRunSnapshot(previous.schemaVersion(), previous.runId(), revision, status, previous.request(), previous.policy(), previous.catalog(),
                new AgentBudgetSnapshot(context.budget().limits(), context.budget().deadlines(), context.budget().snapshot(), repairs, binding.maxRepairs()),
                phase, nextState, nextArtifacts, nextEntities, previous.leaseUntil(), previous.runDeadline(), revision * EventPosition.SEQUENCE_BLOCK, reason);
    }

    private static List<Artifact> merge(List<Artifact> previous, List<Artifact> added) {
        var values = new LinkedHashMap<String, Artifact>();
        previous.forEach(artifact -> values.put(artifact.artifactId(), artifact));
        for (var artifact : added) {
            var existing = values.putIfAbsent(artifact.artifactId(), artifact);
            if (existing != null && !existing.equals(artifact)) throw new IllegalArgumentException("ARTIFACT_ID_CONFLICT");
        }
        if (values.size() > 128) throw SnapshotCapacity.exceeded();
        return List.copyOf(values.values());
    }

    /** 从 SDK Hook 返回已经提交的无模型终态，不表示需要重试。 */
    static final class Finished extends RuntimeException {
        Finished() { super(null, null, false, false); }
    }
}
