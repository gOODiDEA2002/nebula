package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.api.*;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.*;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.*;
import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;
import io.nebula.ai.core.model.ToolCall;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class SpringAiAgentRuntimeTest {
    static final Map<String, Object> OBJECT = Map.of("type", "object");
    static final Map<String, Object> EMPTY = Map.of("type", "object", "additionalProperties", false,
            "description", "Look up accepted evidence for the current task.");
    static final Map<String, Object> PROPOSAL = Map.of("type", "object", "properties", Map.of("decision", Map.of("type", "string")),
            "required", List.of("decision"), "additionalProperties", false);

    /** 仅测试用内存 store；通过正式协议编解码，绝不由生产自动配置选择。 */
    static final class Store implements AgentRunStore {
        volatile AgentRunSnapshot saved;
        final List<AgentRunSnapshot> commits = new CopyOnWriteArrayList<>();
        int begins; int loads; int attempts; int loseAckAt = -1; int conflictAt = -1; int failAt = -1; boolean damagedAck;
        boolean failBegin; boolean damagedBegin;
        String owner;
        @Override public BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial, AgentExecutionContext context) {
            begins++;
            if (failBegin) throw new IllegalStateException("unreachable database");
            if (saved != null) return new BeginRunResult(BeginRunResult.Status.EXISTING, saved);
            saved = roundTrip(initial); owner = context.executionId();
            return new BeginRunResult(BeginRunResult.Status.CREATED, damagedBegin ? changedState(saved) : saved);
        }
        @Override public CommitResult commit(String runId, long revision, AgentRunSnapshot next, AgentExecutionContext context) {
            attempts++;
            if (!owner.equals(context.executionId()) || saved.revision() != revision || next.revision() == conflictAt) {
                return new CommitResult(CommitResult.Status.CONFLICT, saved);
            }
            if (next.revision() == failAt) throw new IllegalStateException("unreachable database");
            saved = roundTrip(next); commits.add(saved);
            if (next.revision() == loseAckAt) throw new IllegalStateException("lost response");
            return new CommitResult(CommitResult.Status.COMMITTED, damagedAck ? changedState(saved) : saved);
        }
        @Override public Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) { loads++; return Optional.ofNullable(saved); }
        static AgentRunSnapshot roundTrip(AgentRunSnapshot snapshot) { return ProtocolCodec.readSnapshot(ProtocolCodec.write(snapshot)); }
        static AgentRunSnapshot changedState(AgentRunSnapshot value) {
            return new AgentRunSnapshot(value.schemaVersion(), value.runId(), value.revision(), value.status(), value.request(), value.policy(), value.catalog(),
                    value.budget(), value.phase(), Map.of("tampered", true), value.artifacts(), value.entities(), value.leaseUntil(), value.runDeadline(), value.eventSequence(), value.reasonCode());
        }
    }

    static final class Fixture implements AutoCloseable {
        final Store store = new Store();
        final AtomicLong now = new AtomicLong();
        final ExecutionBudget budget;
        final AgentExecutionContext context;
        final SourceExecutionPool models = new SourceExecutionPool(1, 2);
        final SourceExecutionPool sources = new SourceExecutionPool(2, 4);
        final List<AgentEvent> events = new CopyOnWriteArrayList<>();
        final List<ChatRequest> prompts = new ArrayList<>();
        final List<String> received = new ArrayList<>();
        final ArrayDeque<ChatResponse> responses = new ArrayDeque<>();
        final ToolCatalogSnapshot.Descriptor descriptor = new ToolCatalogSnapshot.Descriptor("lookup", "local", "lookup_wire", "v1", true,
                Set.of("read"), ToolCatalogSnapshot.DataClass.PUBLIC, "v1", EMPTY, OBJECT, Map.of());
        final AgentRunRequest request = new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", Map.of("query", "test"),
                AgentRunRequest.hash("task", "v1", Map.of("query", "test"), null), null);
        int modelCalls; int toolCalls; int finalizeCalls; int repairs = 2;
        long meterUpper = 1000;
        int historyRetainedRounds;
        long contextLimit = 10000;
        boolean measureRequest;
        boolean parallelTools;
        final List<Long> measuredRequests = new ArrayList<>();
        String forcedAssessment; boolean initialVerified; boolean failSource; boolean badUpdate; boolean failModel; boolean failSink;
        List<Artifact> initialArtifacts = List.of();
        Map<String, Object> initialState;
        ToolBinding toolOverride;
        Runnable beforeGateway = () -> { };
        /** 仅进程中断测试使用：改用跨进程共享的文件存储与账本，并放大模型超时避免在被杀前先超时收尾。 */
        AgentRunStore storeOverride; AgentAttemptLedger ledgerOverride; Duration modelTimeout = Duration.ofSeconds(2);
        Fixture() { this(8); }
        Fixture(int modelLimit) {
            budget = new ExecutionBudget(new ExecutionBudget.Limits(modelLimit, 64, 128, 100000, 10000),
                    new ExecutionBudget.Deadlines(60000, 90000, 120000, 1), now::get);
            context = new AgentExecutionContext(new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                    Set.of("read"), Set.of(ToolCatalogSnapshot.DataClass.PUBLIC)), budget, new CancellationSignal(), Clock.systemUTC(), "trace");
        }
        AgentTaskPolicy policy = new AgentTaskPolicy() {
            @Override public TaskAssessment assess(AgentRunView run) {
                String action = forcedAssessment != null ? forcedAssessment : Boolean.TRUE.equals(run.state().get("verified")) ? "FINALIZE" : "CONTINUE";
                return new TaskAssessment("1.0", action, action.equals("CONTINUE") ? "VERIFY" : "FINALIZE",
                        action.equals("CONTINUE") ? List.of("lookup") : List.of(), List.of(), action.equals("CLARIFY") ? artifact("CLARIFICATION") : null);
            }
            @Override public TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result) {
                received.add(result.status());
                if (badUpdate) return new TaskUpdate("1.0", "other-run", Map.of("verified", true), List.of(), List.of());
                return new TaskUpdate("1.0", run.runId(), Map.of("verified", result.status().equals("OK"), "lastStatus", result.status()), List.of(), List.of());
            }
            @Override public FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal) {
                finalizeCalls++;
                if (!"accept".equals(proposal.payload().get("decision")) || !Boolean.TRUE.equals(run.state().get("verified"))) {
                    return new FinalizationResult("1.0", "REJECTED", List.of(), List.of(), List.of("MISSING_FACT"));
                }
                return new FinalizationResult("1.0", "COMPLETE", List.of(artifact("RESULT")), List.of(), List.of());
            }
            @Override public TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason) {
                return new TerminalDecision("1.0", reason == StopReason.CANCELLED ? "CANCELLED" : "FAILED", reason.name(), List.of(), List.of());
            }
        };

        Artifact artifact(String type) { return new Artifact(type.toLowerCase(Locale.ROOT), type, "1.0", Map.of("value", "verified text"), List.of(), "COMPLETE", context.now().toString()); }
        AgentTaskBinding binding() {
            var tool = new ToolBinding(descriptor, new AgentToolSource() {
                public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(descriptor)); }
                public AgentToolResult invoke(ToolInvocation call, AgentExecutionContext ctx) {
                    toolCalls++; ctx.toolPermit().remoteAttempt();
                    if (failSource) throw new IllegalStateException("private provider details");
                    var used = ctx.toolPermit().usage();
                    return new AgentToolResult("1.0", call.runId(), call.invocationId(), "lookup", "OK", Map.of("value", "known"), List.of(),
                            new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage("subject", "FOUND", true, 1, "NONE", null))),
                            new ToolUsage(used.remoteRequests(), used.modelCalls(), used.chargedTokens(), used.estimatedAttempts()),
                            List.of(new SourceTrace("source-trace", "source", "local", "PASSED", true, "OK", 1, 0, "UNKNOWN", null, null, null)), null);
                }
            }, (run, args, ctx) -> new ToolCallPlan(List.of("subject"), new ExecutionBudget.Cost(1, 0, 0), true), new ToolResultProjector() {
                public String version() { return "v1"; }
                public ToolProjection project(AgentToolResult result, AgentExecutionContext ctx) { return new ToolProjection(result.modelView(), result.artifacts(), result.coverage()); }
            }, new ToolResultLimits(262144, 16384), Duration.ofSeconds(2));
            return new AgentTaskBinding(new TaskPolicyVersion("task", "v1", "v1", "v1", "v1", "v1"), "UNDERSTAND", policy,
                    (run, resolved, call) -> ToolDecision.allow(), List.of(toolOverride == null ? tool : toolOverride),
                    (run, assessment) -> List.of(ChatMessage.system("Use only registered evidence."), ChatMessage.user("test")),
                    (input, ctx) -> new TaskUpdate("1.0", input.runId(), initialState == null ? Map.of("verified", initialVerified) : initialState,
                            initialArtifacts, List.of()),
                    SchemaRegistry.compile(OBJECT), SchemaRegistry.compile(OBJECT),
                    Map.of("RESULT:1.0", SchemaRegistry.compile(OBJECT), "CLARIFICATION:1.0", SchemaRegistry.compile(OBJECT)),
                    ValidatedProposal.register("draft", "v1", PROPOSAL), new AgentModelProfile("test", "model", 100, contextLimit, modelTimeout, historyRetainedRounds),
                    repairs, Duration.ofMinutes(3), parallelTools);
        }
        SpringAiAgentRuntime runtime() {
            AgentModelGateway gateway = (prompt, ctx) -> {
                beforeGateway.run(); ctx.modelPermit().start(); modelCalls++; prompts.add(prompt);
                if (modelCalls > 1 && storeOverride == null) assertThat(store.commits).as("previous tool/rejection round was committed").isNotEmpty();
                if (failModel) throw new java.io.IOException("private transport body");
                return responses.removeFirst();
            };
            var meter = new ModelInputMeter() {
                public String id() { return "test-only-meter"; }
                public long tokenUpperBound(ChatRequest prompt) {
                    long upper = measureRequest ? requestBytes(prompt) + prompt.getMaxTokens() + 256L : meterUpper;
                    measuredRequests.add(upper);
                    return upper;
                }
            };
            return new SpringAiAgentRuntime((input, ctx) -> binding(), new AgentModelExecutor(gateway, meter, models, ledgerOverride == null ? new RecordingLedger() : ledgerOverride),
                    storeOverride == null ? store : storeOverride, sources,
                    event -> { if (failSink) throw new IllegalStateException("disconnected"); events.add(event); }, (event, delivery) -> { }, 32, Duration.ofSeconds(1));
        }
        AgentRunResult execute() { return runtime().execute(request, context); }
        public void close() { context.close(); models.close(); sources.close(); }
    }

    static ChatResponse tool(String id, String name, String arguments) {
        return ChatResponse.builder().content("").toolCalls(List.of(new ToolCall(id, name, arguments)))
                .finishReason("tool_calls").usage(new ChatResponse.Usage(10, 5, 15)).build();
    }
    static ChatResponse draft(String decision) { return ChatResponse.builder().content("{\"decision\":\"" + decision + "\"}")
            .finishReason("stop").usage(new ChatResponse.Usage(11, 6, 17)).build(); }
    static void happy(Fixture f) { f.responses.add(tool("call-1", "lookup_wire", "{}")); f.responses.add(draft("accept")); }

    static int requestBytes(ChatRequest request) {
        return tools.jackson.databind.json.JsonMapper.shared().writeValueAsBytes(request).length;
    }

    @Test void finalGatewayRequestUsesControlledToolDescriptionAndUnchangedSchema() {
        try (var f = new Fixture()) {
            happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.prompts.getFirst().getTools().getFirst().getDescription()).isEqualTo("Look up accepted evidence for the current task.");
            assertThat(f.prompts.getFirst().getTools().getFirst().getParametersSchema()).containsEntry("additionalProperties", false);
        }
    }

    @Test void formalSdkLoopFoldsCompleteToolAndRepairRoundsAndMetersTheActualRequest() throws Exception {
        long fullBytes = 0;
        List<Object> fullReceipts = List.of();
        for (int retained : new int[] {0, 2}) {
            try (var f = new Fixture()) {
                f.historyRetainedRounds = retained; f.measureRequest = true; f.contextLimit = 30000;
                f.forcedAssessment = "CONTINUE"; f.parallelTools = true;
                var ledger = new RecordingLedger(); f.ledgerOverride = ledger;
                for (int index = 0; index < 3; index++) {
                    f.responses.add(ChatResponse.builder().content("reasoning " + index + " " + "details ".repeat(200))
                            .toolCalls(List.of(new ToolCall("a" + index, "lookup_wire", "{}"), new ToolCall("b" + index, "lookup_wire", "{}")))
                            .usage(new ChatResponse.Usage(10, 5, 15)).build());
                    if (index == 1) f.responses.add(draft("reject"));
                }
                f.responses.add(draft("reject")); f.responses.add(draft("accept"));
                var result = f.execute();
                assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
                assertThat(result.snapshot().state()).containsEntry("verified", true);
                assertThat(result.snapshot().artifacts()).filteredOn(a -> "TOOL_RESULT".equals(a.payload().get("kind"))).hasSize(6);
                assertThat(result.snapshot().budget().counters().tools()).isEqualTo(6);
                assertThat(result.snapshot().budget().counters().remote()).isEqualTo(6);
                assertThat(f.prompts).hasSize(6);
                assertThat(ledger.opened).extracting(AgentAttemptLedger.Attempt::tokenUpperBound).containsExactlyElementsOf(f.measuredRequests);
                var latest = f.prompts.getLast();
                var receipts = result.snapshot().artifacts().stream().filter(a -> "TOOL_RESULT".equals(a.payload().get("kind")))
                        .map(a -> a.payload().get("value")).toList();
                assertThat(f.measuredRequests.getLast()).isEqualTo(requestBytes(latest) + 356L);
                var assistants = latest.getMessages().stream().filter(m -> m.getRole() == ChatMessage.MessageRole.ASSISTANT).toList();
                assertThat(assistants).hasSize(5);
                assertThat(assistants.get(3).getContent()).startsWith("reasoning 2 ");
                assertThat(assistants.get(4).getContent()).isEqualTo("{\"decision\":\"reject\"}");
                var replies = latest.getMessages().stream().filter(m -> m.getRole() == ChatMessage.MessageRole.TOOL_RESPONSE).toList();
                assertThat(replies).extracting(ChatMessage::getToolCallId).containsExactly("a0", "b0", "a1", "b1", "a2", "b2");
                if (retained == 0) {
                    fullBytes = requestBytes(latest);
                    fullReceipts = receipts;
                    assertThat(assistants.getFirst().getContent()).startsWith("reasoning 0 ");
                    assertThat(replies).allMatch(m -> m.getContent().contains("known"));
                } else {
                    assertThat(receipts).containsExactlyElementsOf(fullReceipts);
                    assertThat(requestBytes(latest)).isLessThan((int) fullBytes);
                    assertThat(assistants.subList(0, 3)).allMatch(m -> m.getContent().isEmpty());
                    assertThat(replies.subList(0, 4)).allMatch(m -> m.getContent().contains("\"omitted\":true") && !m.getContent().contains("known"));
                    assertThat(replies.subList(4, 6)).allMatch(m -> m.getContent().contains("known"));
                }
                var output = java.nio.file.Path.of("target", "agent-history-verification");
                java.nio.file.Files.createDirectories(output);
                java.nio.file.Files.write(output.resolve("history-" + retained + ".json"),
                        tools.jackson.databind.json.JsonMapper.shared().writeValueAsBytes(Map.of(
                                "historyRetainedRounds", retained, "lastRequestBytes", requestBytes(latest),
                                "lastRequestJson", tools.jackson.databind.json.JsonMapper.shared().writeValueAsString(latest),
                                "meterUpperBounds", f.measuredRequests, "requests", f.prompts)));
            }
        }
    }

    @Test void actualOversizedBaseNeverOpensLedgerOrDispatchesGateway() {
        try (var f = new Fixture()) {
            f.measureRequest = true; f.contextLimit = 100; f.historyRetainedRounds = 2;
            var ledger = new RecordingLedger(); f.ledgerOverride = ledger;
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("CONTEXT_LIMIT");
            assertThat(f.modelCalls).isZero(); assertThat(ledger.opened).isEmpty();
            assertThat(f.budget.snapshot().models()).isZero();
        }
    }

    @Test void foldedRequestStillOverLimitStopsBeforeOpeningAnotherLedgerAttempt() {
        try (var f = new Fixture()) {
            f.historyRetainedRounds = 1; f.measureRequest = true; f.forcedAssessment = "CONTINUE";
            f.contextLimit = 4000;
            var ledger = new RecordingLedger(); f.ledgerOverride = ledger;
            f.responses.add(tool("earlier", "lookup_wire", "{}"));
            f.responses.add(ChatResponse.builder().content("details ".repeat(400))
                    .toolCalls(List.of(new ToolCall("a", "lookup_wire", "{}"))).usage(new ChatResponse.Usage(10, 5, 15)).build());
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("CONTEXT_LIMIT");
            assertThat(f.modelCalls).isEqualTo(2); assertThat(ledger.opened).hasSize(2);
            assertThat(f.budget.snapshot().models()).isEqualTo(2);
        }
    }

    @Test void realSdkLoopUsesFormalToolsAndCommitsBeforeReturningSuccess() {
        try (var f = new Fixture()) {
            happy(f); var result = f.execute();
            assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.modelCalls).isEqualTo(2); assertThat(f.toolCalls).isEqualTo(1);
            assertThat(f.store.commits).extracting(AgentRunSnapshot::status).containsExactly("RUNNING", "COMPLETED");
            assertThat(result.snapshot().budget().counters().chargedTokens()).isEqualTo(32);
            assertThat(result.snapshot().budget().counters().remote()).isEqualTo(1);
            assertThat(f.prompts.get(0).getTools()).hasSize(1); assertThat(f.prompts.get(1).getTools()).isEmpty();
            assertThat(f.prompts.get(1).getMessages()).filteredOn(m -> m.getRole() == ChatMessage.MessageRole.TOOL_RESPONSE).hasSize(1);
            assertThat(f.events).filteredOn(e -> e.type() == AgentEvent.Kind.SNAPSHOT_COMMITTED).extracting(AgentEvent::revision).containsExactly(1L, 2L);
            assertThat(result.snapshot().artifacts()).anyMatch(a -> a.type().equals("RESULT"));
            assertThat(result.snapshot().artifacts()).filteredOn(RuntimeArtifacts::reserved).hasSize(2);
        }
    }

    @Test void structureAndSemanticRejectionsShareOneRepairBudgetAndArePersisted() {
        try (var f = new Fixture()) {
            f.initialVerified = true;
            f.responses.add(ChatResponse.simple("not json")); f.responses.add(draft("reject")); f.responses.add(draft("accept"));
            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.finalizeCalls).isEqualTo(2); assertThat(f.toolCalls).isZero();
            assertThat(f.store.commits).extracting(AgentRunSnapshot::reasonCode).containsExactly("PROPOSAL_REJECTED", "PROPOSAL_REJECTED", null);
            assertThat(f.store.saved.budget().proposalRepairs()).isEqualTo(2);
            assertThat(f.prompts.get(2).getMessages()).noneMatch(m -> m.getRole() == ChatMessage.MessageRole.TOOL_RESPONSE);
        }
    }

    @Test void exhaustedRepairBudgetEndsWithoutAnotherModelOrFakeTool() {
        try (var f = new Fixture()) {
            f.initialVerified = true; f.repairs = 1;
            f.responses.add(draft("reject")); f.responses.add(draft("reject"));
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("REPAIR_LIMIT");
            assertThat(f.modelCalls).isEqualTo(2); assertThat(f.toolCalls).isZero();
            assertThat(f.store.saved.status()).isEqualTo("FAILED");
        }
    }

    @Test void clarifyAndFailAreCommittedWithoutAnyModelCall() {
        for (String action : List.of("CLARIFY", "FAIL")) {
            try (var f = new Fixture()) {
                f.forcedAssessment = action;
                assertThat(f.execute().snapshot().status()).isEqualTo(action.equals("CLARIFY") ? "CLARIFIED" : "FAILED");
                assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero();
                assertThat(f.store.commits).hasSize(1);
            }
        }
    }

    @Test void synthesizedFinalizeToolRequestUsesRepairWithoutDispatchingSources() {
        try (var f = new Fixture()) {
            f.initialVerified = true;
            f.responses.add(tool("call", "lookup_wire", "{\"secret\":\"private-finalize-argument\"}"));
            f.responses.add(draft("accept"));
            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.prompts.getLast().getMessages().toString()).doesNotContain("private-finalize-argument", "lookup_wire");
            assertThat(f.toolCalls).isZero(); assertThat(f.modelCalls).isEqualTo(2);
            assertThat(f.store.commits).extracting(AgentRunSnapshot::reasonCode)
                    .containsExactly("PROPOSAL_REJECTED", null);
            assertThat(f.prompts.getLast().getTools()).isEmpty();
        }
    }

    @Test void malformedArgumentsReceiveARecordedFailureBeforeAValidRetry() {
        try (var f = new Fixture()) {
            f.responses.add(tool("bad", "lookup_wire", "{")); happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.received).containsExactly("FAILED", "OK"); assertThat(f.toolCalls).isEqualTo(1);
            assertThat(f.prompts.get(1).getMessages()).anyMatch(m -> m.getRole() == ChatMessage.MessageRole.TOOL_RESPONSE && m.getContent().contains("INVALID_ARGUMENTS"));
        }
    }

    @Test void unknownToolIsDeniedWithoutRawCallbackDispatch() {
        try (var f = new Fixture()) {
            f.responses.add(tool("bad", "invented", "{}")); happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.received).containsExactly("DENIED", "OK"); assertThat(f.toolCalls).isEqualTo(1);
        }
    }

    @Test void aSourceFailureRemainsARecordedFailureAndCannotSatisfyCompletion() {
        try (var f = new Fixture()) {
            f.failSource = true; f.repairs = 0; happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("FAILED");
            assertThat(f.received).containsExactly("FAILED");
            assertThat(ProtocolCodec.write(f.store.saved)).doesNotContain("private provider details").contains("TOOL_EXECUTION_FAILED");
            assertThat(f.store.saved.budget().counters().remote()).isEqualTo(1);
        }
    }

    @Test void invalidTaskUpdateDoesNotReplaceStateButKeepsTheExecutionReceipt() {
        try (var f = new Fixture()) {
            f.badUpdate = true; happy(f);
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("INVALID_TASK_UPDATE");
            assertThat(f.store.saved.state()).containsEntry("verified", false);
            assertThat(ProtocolCodec.write(f.store.saved)).contains("TOOL_RESULT");
            assertThat(f.modelCalls).isEqualTo(1);
        }
    }

    @Test void lostCommitAcknowledgementReadsBackWithoutReexecuting() {
        for (int revision : List.of(1, 2)) {
            try (var f = new Fixture()) {
                f.store.loseAckAt = revision; happy(f);
                assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
                assertThat(f.store.loads).isEqualTo(1); assertThat(f.store.attempts).isEqualTo(2);
                assertThat(f.modelCalls).isEqualTo(2); assertThat(f.toolCalls).isEqualTo(1);
            }
        }
    }

    @Test void anUnconfirmedInitialSnapshotStopsBeforeAnyModelOrToolCall() {
        try (var f = new Fixture()) {
            f.store.failBegin = true; happy(f);
            assertThatThrownBy(f::execute).isInstanceOf(AgentStorageException.class).hasMessage("BEGIN_UNCONFIRMED");
            assertThat(f.store.begins).isEqualTo(1); assertThat(f.store.attempts).isZero(); assertThat(f.store.saved).isNull();
            assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero(); assertThat(f.events).isEmpty();
        }
    }

    @Test void aTamperedBeginAcknowledgementIsRejectedBeforeTheSdkLoopStarts() {
        try (var f = new Fixture()) {
            f.store.damagedBegin = true; happy(f);
            assertThatThrownBy(f::execute).isInstanceOf(AgentStorageException.class).hasMessage("BEGIN_ACK_MISMATCH");
            assertThat(f.store.begins).isEqualTo(1); assertThat(f.store.attempts).isZero();
            assertThat(f.store.saved.status()).isEqualTo("CREATED");
            assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero(); assertThat(f.events).isEmpty();
        }
    }

    @Test void commitFailureAndMismatchNeverEmitSuccessOrTryASecondTerminal() {
        for (String mode : List.of("failure", "mismatch", "conflict")) {
            try (var f = new Fixture()) {
                if (mode.equals("failure")) f.store.failAt = 1;
                if (mode.equals("mismatch")) f.store.damagedAck = true;
                if (mode.equals("conflict")) f.store.conflictAt = 1;
                happy(f);
                assertThatThrownBy(f::execute).isInstanceOf(AgentStorageException.class);
                assertThat(f.store.attempts).isEqualTo(1); assertThat(f.modelCalls).isEqualTo(1);
                assertThat(f.events).noneMatch(e -> e.type() == AgentEvent.Kind.SNAPSHOT_COMMITTED);
            }
        }
    }

    @Test void repeatedCompletedMessageReturnsTheOriginalSnapshotWithoutCalls() {
        try (var f = new Fixture()) {
            happy(f); var first = f.execute(); var second = f.execute();
            assertThat(second.reused()).isTrue(); assertThat(second.snapshot()).isEqualTo(first.snapshot());
            assertThat(f.modelCalls).isEqualTo(2); assertThat(f.toolCalls).isEqualTo(1); assertThat(f.store.attempts).isEqualTo(2);
        }
    }

    @Test void anActiveRunCannotStartASecondSdkLoop() {
        try (var f = new Fixture()) {
            happy(f); f.store.conflictAt = 1;
            assertThatThrownBy(f::execute).isInstanceOf(AgentStorageException.class);
            assertThatThrownBy(f::execute).hasMessage("RUN_ALREADY_ACTIVE");
            assertThat(f.modelCalls).isEqualTo(1);
        }
    }

    @Test void transportFailureIsSanitizedAndItsUsageRemainsCharged() {
        try (var f = new Fixture()) {
            f.failModel = true;
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("MODEL_FAILED");
            assertThat(f.store.saved.budget().counters().chargedTokens()).isEqualTo(1000);
            assertThat(ProtocolCodec.write(f.store.saved)).doesNotContain("private transport body");
        }
    }

    @Test void cancellationAndDeliveryFailureDoNotTurnIntoUnpersistedSuccess() {
        try (var f = new Fixture()) {
            f.context.cancellation().cancel();
            assertThat(f.execute().snapshot().status()).isEqualTo("CANCELLED");
            assertThat(f.modelCalls).isZero();
        }
        try (var f = new Fixture()) {
            f.failSink = true; happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.store.saved.status()).isEqualTo("COMPLETED");
        }
    }

    @Test void contextRejectionHappensBeforeTransportAndPreservesTheInput() {
        try (var f = new Fixture()) {
            f.meterUpper = 11000;
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("CONTEXT_LIMIT");
            assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero();
            assertThat(f.store.saved.request()).isEqualTo(f.request);
        }
    }

    @Test void theWholeExecutedBatchIsRecordedEvenIfTheFirstPolicyUpdateFails() {
        try (var f = new Fixture()) {
            f.badUpdate = true;
            f.responses.add(ChatResponse.builder().content("").toolCalls(List.of(new ToolCall("a", "lookup_wire", "{}"),
                    new ToolCall("b", "lookup_wire", "{}"))).usage(new ChatResponse.Usage(10, 5, 15)).build());
            assertThat(f.execute().snapshot().status()).isEqualTo("FAILED");
            assertThat(f.toolCalls).isEqualTo(2);
            assertThat(f.store.saved.artifacts()).filteredOn(a -> a.payload().get("kind").equals("TOOL_RESULT")).hasSize(2);
            assertThat(f.store.saved.budget().counters().remote()).isEqualTo(2);
            assertThat(f.store.saved.state()).containsEntry("verified", false);
        }
    }

    @Test void aDuplicateToolCallIdIsRejectedBeforeSourceDispatch() {
        try (var f = new Fixture()) {
            f.responses.add(ChatResponse.builder().content("").toolCalls(List.of(new ToolCall("same", "lookup_wire", "{}"),
                    new ToolCall("same", "lookup_wire", "{}"))).usage(new ChatResponse.Usage(10, 5, 15)).build());
            assertThat(f.execute().snapshot().reasonCode()).isEqualTo("INVALID_MODEL_RESPONSE");
            assertThat(f.toolCalls).isZero();
        }
    }

    /** 测试用尝试账本：只记录调用，不代表任何持久化实现。 */
    static final class RecordingLedger implements AgentAttemptLedger {
        final List<Attempt> opened = new java.util.ArrayList<>();
        final List<ExecutionBudget.Settlement> settled = new java.util.ArrayList<>();
        public void opened(Attempt attempt) { opened.add(attempt); }
        public void settled(Attempt attempt, ExecutionBudget.Settlement settlement, java.time.Instant at) { settled.add(settlement); }
    }
}
