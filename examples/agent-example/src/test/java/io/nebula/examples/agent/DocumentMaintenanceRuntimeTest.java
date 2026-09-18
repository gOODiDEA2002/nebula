package io.nebula.examples.agent;

import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.AgentModelExecutor;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.ToolBinding;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.spring.agent.SpringAiAgentRuntime;
import io.nebula.examples.agent.port.CharacterModelInputMeter;
import io.nebula.examples.agent.port.InMemoryAttemptLedger;
import io.nebula.examples.agent.support.*;
import io.nebula.examples.agent.task.DocumentMaintenanceTask;
import io.nebula.examples.agent.tool.*;
import io.nebula.ai.core.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentMaintenanceRuntimeTest {
    @TempDir Path temp;
    // 功能回归保留有限等待，但不使用 CLI 的短时限衡量 CI 执行速度；超时行为由框架专项测试覆盖。
    private static final Duration FUNCTIONAL_WAIT = Duration.ofMinutes(2);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-18T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void realCliBudgetStartsWithActiveExecutionAndCommitWindows() {
        var budget = DocumentMaintenanceApplication.executionBudget();
        budget.requireCurrentResult(ExecutionBudget.Purpose.EXECUTION);
        budget.requireCommitTime();
        assertThat(budget.remainingMillis(ExecutionBudget.Purpose.EXECUTION)).isBetween(80_000L, 90_000L);
        assertThat(budget.remainingCommitMillis()).isBetween(170_000L, 180_000L);
    }

    @Test
    void runtimeDynamicallySearchesReadsWritesVerifiesAndPersistsConfirmedRun() {
        var result = execute("apply", true, "请更新 Atlas SDK 到 1.x 最新稳定版", "apply");
        assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
        assertThat(result.workspace().read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.2");
        assertThat(result.effects().findByRunId(result.owner(), result.runId())).singleElement()
                .extracting(io.nebula.ai.agent.tool.ToolEffectRecord::state)
                .isEqualTo(io.nebula.ai.agent.tool.ToolEffectState.VERIFIED);
        assertThat(result.store().loadUnscopedForInspection(result.runId()).status()).isEqualTo("COMPLETED");
        assertThat(result.gateway().turns()).isEqualTo(5);
        String cliFacts = DocumentMaintenanceApplication.factsJson(result.runId(), "COMPLETED", true, Map.of(),
                result.effects().findByRunId(result.owner(), result.runId()));
        assertThat(ProtocolJson.readObject(cliFacts)).containsEntry("runConfirmed", true);
        assertThat(cliFacts).contains("VERIFIED", "operationId");
        assertThat(result.snapshot().artifacts().stream()
                .filter(artifact -> "DOCUMENT_RESULT".equals(artifact.type())).toList()).singleElement()
                .satisfies(artifact -> assertThat(artifact.payload()).containsEntry("diff",
                        "-当前依赖：Atlas SDK 1.4.0\n+当前依赖：Atlas SDK 1.4.2"));
    }

    @Test
    void applyModeWithQueryOnlyIntentCannotExposeWriteAndLeavesNoEffect() {
        var result = execute("apply", false, "仅查看是否需要升级，不要更新", "query-only");
        assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
        assertThat(result.workspace().read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.0");
        assertThat(result.effects().findByRunId(result.owner(), result.runId())).isEmpty();
        assertThat(result.gateway().offeredWrite()).isFalse();
    }

    @Test
    void intentClassifierIsConservativeForNegationAndQuestions() {
        assertThat(DocumentMaintenanceApplication.explicitModification("请更新到最新稳定版")).isTrue();
        assertThat(DocumentMaintenanceApplication.explicitModification(
                "把接入指南中 Atlas SDK 的版本更新到最新的 1.x 稳定版，其他内容保持不变。")).isTrue();
        assertThat(DocumentMaintenanceApplication.explicitModification("不要更新，只查询最新版本")).isFalse();
        assertThat(DocumentMaintenanceApplication.explicitModification("仅查看是否需要升级")).isFalse();
        assertThat(DocumentMaintenanceApplication.explicitModification("查询当前是什么版本")).isFalse();
        assertThat(DocumentMaintenanceApplication.requestedProduct("查询 Nebula SDK 1.x 最新稳定版本")).isEqualTo("Nebula SDK");
        assertThat(DocumentMaintenanceApplication.requestedProduct("查询 Orion SDK 1.x 最新稳定版本")).isEqualTo("Orion SDK");
    }

    @Test
    void nonAtlasProductReturnsNoMatchWithoutReadingOrWriting() {
        var result = execute("query", false, "查询 Nebula SDK 1.x 最新稳定版本", "missing", "Nebula SDK");
        assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
        assertThat(result.effects().findByRunId(result.owner(), result.runId())).isEmpty();
        assertThat(result.workspace().read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.0");
        assertThat(result.snapshot().artifacts().stream().filter(artifact -> "DOCUMENT_RESULT".equals(artifact.type())).toList()).singleElement().satisfies(artifact ->
                assertThat(artifact.payload()).containsEntry("outcome", "NO_MATCH"));
    }

    @Test
    void terminalSnapshotCommitFailureKeepsUpdatedBytesAndVerifiedEffectButRunIsUnconfirmed() {
        String runId = "run-terminal-commit-failure";
        var workspace = ExampleWorkspace.initialize(temp, "session-terminal-commit-failure");
        var effects = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
        var persistent = new PersistentRunStore(workspace.stateDirectory());
        AgentRunStore failingTerminalStore = new AgentRunStore() {
            @Override public BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial,
                                                   AgentExecutionContext context) {
                return persistent.begin(request, initial, context);
            }

            @Override public CommitResult commit(String requestedRunId, long expectedRevision,
                                                 AgentRunSnapshot snapshot, AgentExecutionContext context) {
                if (Set.of("COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(snapshot.status())) {
                    throw new IllegalStateException("injected terminal commit failure");
                }
                return persistent.commit(requestedRunId, expectedRevision, snapshot, context);
            }

            @Override public Optional<AgentRunSnapshot> load(String requestedRunId, AgentExecutionContext context) {
                return persistent.load(requestedRunId, context);
            }
        };
        var gateway = new DynamicGateway();
        var identity = new ToolCatalogSnapshot.Identity(runId, "app", "service", "user", "scope",
                Set.of(DocumentMaintenanceToolCatalog.READ_SCOPE, DocumentMaintenanceToolCatalog.WRITE_SCOPE),
                Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var owner = io.nebula.ai.agent.tool.ToolEffectOwnerKey.from(identity);
        var budget = new ExecutionBudget(new ExecutionBudget.Limits(16, 32, 32, 2_000_000, 500_000),
                new ExecutionBudget.Deadlines(300_000, 360_000, 420_000, 1), new AtomicLong()::get);
        var profile = new AgentModelProfile("test", "test-model", 512, 100_000, FUNCTIONAL_WAIT, 0);
        var binding = functionalBinding(workspace, effects, profile, DocumentFaults.NONE);
        Map<String, Object> input = Map.of("instruction", "请更新 Atlas SDK 到 1.x 最新稳定版", "mode", "apply",
                "explicitModification", true, "product", "Atlas SDK", "path", ExampleWorkspace.DOCUMENT);
        var request = new AgentRunRequest("1.0", runId, "session", "message", DocumentMaintenanceTask.TASK_ID,
                DocumentMaintenanceTask.TASK_VERSION, input,
                AgentRunRequest.hash(DocumentMaintenanceTask.TASK_ID, DocumentMaintenanceTask.TASK_VERSION, input, null), null);

        try (var modelPool = new SourceExecutionPool(1, 8); var sourcePool = new SourceExecutionPool(2, 16);
             var context = new AgentExecutionContext(identity, budget, new CancellationSignal(), CLOCK, "trace")) {
            var models = new AgentModelExecutor(gateway, new CharacterModelInputMeter(512), modelPool,
                    new InMemoryAttemptLedger());
            var runtime = new SpringAiAgentRuntime((ignored, ignoredContext) -> binding, models, failingTerminalStore,
                    sourcePool, event -> { }, (event, delivery) -> { }, 64, Duration.ZERO,
                    io.nebula.ai.agent.metrics.NoopAgentMetrics.INSTANCE, effects);

            assertThatThrownBy(() -> runtime.execute(request, context))
                    .isInstanceOf(AgentStorageException.class)
                    .hasMessage("STORAGE_UNCONFIRMED");
        }

        assertThat(workspace.read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.2");
        assertThat(effects.findByRunId(owner, runId)).singleElement()
                .extracting(io.nebula.ai.agent.tool.ToolEffectRecord::state)
                .isEqualTo(io.nebula.ai.agent.tool.ToolEffectState.VERIFIED);
        AgentRunSnapshot visible = persistent.loadUnscopedForInspection(runId);
        boolean runConfirmed = Set.of("COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(visible.status());
        assertThat(runConfirmed).isFalse();
        assertThat(visible.status()).isEqualTo("RUNNING");
    }

    private static AgentTaskBinding functionalBinding(ExampleWorkspace workspace, LocalToolEffectStore effects,
                                                       AgentModelProfile profile, DocumentFaults faults) {
        var binding = DocumentMaintenanceTask.binding(workspace, effects, CLOCK, profile, faults);
        var tools = binding.tools().stream().map(tool -> new ToolBinding(tool.descriptor(), tool.source(),
                tool.planner(), tool.projector(), tool.limits(), FUNCTIONAL_WAIT)).toList();
        return new AgentTaskBinding(binding.version(), binding.initialPhase(), binding.policy(), binding.toolPolicy(),
                tools, binding.prompts(), binding.initializer(), binding.inputSchema(), binding.stateSchema(),
                binding.artifactSchemas(), binding.proposal(), binding.model(), binding.maxRepairs(),
                binding.leaseDuration(), binding.parallelTools());
    }

    private Result execute(String mode, boolean explicit, String instruction, String suffix) {
        return execute(mode, explicit, instruction, suffix, "Atlas SDK");
    }

    private Result execute(String mode, boolean explicit, String instruction, String suffix, String product) {
        String runId = "run-" + suffix;
        var workspace = ExampleWorkspace.initialize(temp, "session-" + suffix);
        var effects = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
        var store = new PersistentRunStore(workspace.stateDirectory());
        var gateway = new DynamicGateway();
        var identity = new ToolCatalogSnapshot.Identity(runId, "app", "service", "user", "scope",
                Set.of(DocumentMaintenanceToolCatalog.READ_SCOPE, DocumentMaintenanceToolCatalog.WRITE_SCOPE),
                Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var budget = new ExecutionBudget(new ExecutionBudget.Limits(16, 32, 32, 2_000_000, 500_000),
                new ExecutionBudget.Deadlines(300_000, 360_000, 420_000, 1), new AtomicLong()::get);
        var profile = new AgentModelProfile("test", "test-model", 512, 100_000, FUNCTIONAL_WAIT, 0);
        var binding = functionalBinding(workspace, effects, profile, DocumentFaults.NONE);
        Map<String, Object> input = Map.of("instruction", instruction, "mode", mode, "explicitModification", explicit, "product", product,
                "path", ExampleWorkspace.DOCUMENT);
        var request = new AgentRunRequest("1.0", runId, "session", "message", DocumentMaintenanceTask.TASK_ID,
                DocumentMaintenanceTask.TASK_VERSION, input,
                AgentRunRequest.hash(DocumentMaintenanceTask.TASK_ID, DocumentMaintenanceTask.TASK_VERSION, input, null), null);
        try (var modelPool = new SourceExecutionPool(1, 8); var sourcePool = new SourceExecutionPool(2, 16);
             var context = new AgentExecutionContext(identity, budget, new CancellationSignal(), CLOCK, "trace")) {
            var models = new AgentModelExecutor(gateway, new CharacterModelInputMeter(512), modelPool, new InMemoryAttemptLedger());
            var runtime = new SpringAiAgentRuntime((ignored, ignoredContext) -> binding, models, store, sourcePool,
                    event -> { }, (event, delivery) -> { }, 64, Duration.ZERO, io.nebula.ai.agent.metrics.NoopAgentMetrics.INSTANCE, effects);
            var result = runtime.execute(request, context);
            return new Result(runId, result, workspace, effects, store, io.nebula.ai.agent.tool.ToolEffectOwnerKey.from(identity), gateway);
        }
    }

    private record Result(String runId, AgentRunResult result, ExampleWorkspace workspace, LocalToolEffectStore effects,
                          PersistentRunStore store, io.nebula.ai.agent.tool.ToolEffectOwnerKey owner, DynamicGateway gateway) {
        AgentRunSnapshot snapshot() { return result.snapshot(); }
    }

    private static final class DynamicGateway implements AgentModelGateway {
        private final AtomicInteger turns = new AtomicInteger();
        private volatile boolean offeredWrite;
        int turns() { return turns.get(); }
        boolean offeredWrite() { return offeredWrite; }

        @Override public ChatResponse nextTurn(ChatRequest request, AgentExecutionContext context) {
            context.modelPermit().start(); turns.incrementAndGet();
            Set<String> offered = request.getTools() == null ? Set.of() : request.getTools().stream().map(ToolDefinition::getName).collect(java.util.stream.Collectors.toSet());
            offeredWrite |= offered.contains(DocumentMaintenanceToolCatalog.REPLACE);
            Map<String, Object> task = request.getMessages().stream().filter(m -> m.getRole() == ChatMessage.MessageRole.USER)
                    .map(ChatMessage::getContent).map(content -> {
                        try { return ProtocolJson.readObject(content); } catch (RuntimeException ignored) { return Map.<String, Object>of(); }
                    }).filter(value -> value.containsKey("acceptedState")).reduce((first, second) -> second).orElseThrow();
            @SuppressWarnings("unchecked") Map<String, Object> state = (Map<String, Object>) task.get("acceptedState");
            if (offered.contains(DocumentMaintenanceToolCatalog.SEARCH) && !Boolean.TRUE.equals(state.get("searchSeen"))) {
                return call("search", DocumentMaintenanceToolCatalog.SEARCH, Map.of("product", task.get("product"), "major", 1, "channel", "stable"));
            }
            if (offered.contains(DocumentMaintenanceToolCatalog.READ)) {
                return call("read-" + turns.get(), DocumentMaintenanceToolCatalog.READ, Map.of("path", ExampleWorkspace.DOCUMENT));
            }
            if (offered.contains(DocumentMaintenanceToolCatalog.REPLACE)) {
                return call("write", DocumentMaintenanceToolCatalog.REPLACE, Map.of("path", ExampleWorkspace.DOCUMENT,
                        "oldText", "当前依赖：Atlas SDK 1.4.0", "newText", "当前依赖：Atlas SDK 1.4.2",
                        "expectedHash", state.get("documentHash"), "releaseRef", state.get("releaseRef")));
            }
            String effect = String.valueOf(state.getOrDefault("effectState", ""));
            String mode = String.valueOf(task.get("mode"));
            String outcome = !Boolean.TRUE.equals(state.get("releaseFound")) ? "NO_MATCH"
                    : "VERIFIED".equals(effect) ? "UPDATED" : "query".equals(mode) ? "ANSWERED" : "PROPOSED";
            List<String> citations = "NO_MATCH".equals(outcome)
                    ? List.of(String.valueOf(state.get("catalogRevision")))
                    : List.of(String.valueOf(state.get("releaseRef")), ExampleWorkspace.DOCUMENT);
            return ChatResponse.builder().model("test-model").content(ProtocolJson.write(Map.of(
                    "outcome", outcome, "answer", "基于已接受证据完成", "citations", citations)))
                    .finishReason("stop").usage(new ChatResponse.Usage(20, 10, 30)).build();
        }

        private ChatResponse call(String id, String tool, Map<String, Object> arguments) {
            return ChatResponse.builder().model("test-model").content("")
                    .toolCalls(List.of(new ToolCall(id, tool, ProtocolJson.write(arguments))))
                    .finishReason("tool_calls").usage(new ChatResponse.Usage(20, 10, 30)).build();
        }
    }
}
