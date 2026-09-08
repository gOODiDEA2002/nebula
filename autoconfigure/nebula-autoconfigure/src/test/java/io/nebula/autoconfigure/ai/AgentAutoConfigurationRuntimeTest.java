package io.nebula.autoconfigure.ai;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nebula.ai.agent.api.*;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.metrics.MicrometerAgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.*;
import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 配置装配出的真实 SDK Runtime 完成中性任务；存储和模型仅为显式本地测试端口。 */
class AgentAutoConfigurationRuntimeTest {
    private static final Map<String, Object> OBJECT = Map.of("type", "object");

    @Test
    void configuredRuntimeCommitsBeforePublishingAndDoesNotRegenerateOnSameMessage() {
        var store = new TestStore();
        var modelCalls = new AtomicInteger();
        var events = new CopyOnWriteArrayList<AgentEvent>();
        var source = mock(AgentToolSource.class);
        var binding = binding(source);
        AgentModelGateway gateway = (request, context) -> {
            assertThat(store.saved).as("begin was confirmed before the first model send").isNotNull();
            context.modelPermit().start();
            modelCalls.incrementAndGet();
            assertThat(request.getTools()).isNullOrEmpty();
            return ChatResponse.builder().content("{}").finishReason("stop")
                    .usage(new ChatResponse.Usage(3, 2, 5)).build();
        };
        AgentEventSink sink = event -> {
            if (event.type() == AgentEvent.Kind.SNAPSHOT_COMMITTED) {
                assertThat(store.saved.revision()).isGreaterThanOrEqualTo(event.revision());
                events.add(event);
            }
        };
        ModelInputMeter meter = new ModelInputMeter() {
            public String id() { return "test-only-meter"; }
            public long tokenUpperBound(ChatRequest request) { return 100; }
        };
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues("nebula.ai.agent.enabled=true", "nebula.ai.agent.events.drain-timeout=1s")
                .withBean(AgentModelGateway.class, () -> gateway).withBean(ModelInputMeter.class, () -> meter)
                .withBean(AgentTaskResolver.class, () -> (request, context) -> binding)
                .withBean(AgentRunStore.class, () -> store).withBean(AgentEventSink.class, () -> sink)
                .withBean(AgentRecoveryStore.class, () -> mock(AgentRecoveryStore.class))
                .withBean(AgentRecoveryPolicyResolver.class, () -> mock(AgentRecoveryPolicyResolver.class))
                .withBean(AgentAttemptLedger.class, () -> mock(AgentAttemptLedger.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .run(application -> {
                    assertThat(application).hasNotFailed();
                    var runtime = application.getBean(AgentRuntime.class);
                    var request = new AgentRunRequest("1.0", "run", "session", "message", "neutral", "v1", Map.of(),
                            AgentRunRequest.hash("neutral", "v1", Map.of(), null), null);
                    try (var context = context()) {
                        var result = runtime.execute(request, context);
                        assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
                        assertThat(result.reused()).isFalse();
                        assertThat(ProtocolCodec.write(result.snapshot())).isEqualTo(ProtocolCodec.write(store.saved));
                    }
                    try (var context = context()) {
                        assertThat(runtime.execute(request, context).reused()).isTrue();
                    }
                    assertThat(modelCalls).hasValue(1);
                    assertThat(store.saved.budget().counters().chargedTokens()).isEqualTo(5);
                    assertThat(events).anyMatch(event -> "COMPLETED".equals(event.status()));
                    verifyNoInteractions(source);
                    assertMetersRecordedRealExecution(application.getBean(MeterRegistry.class));
                });
    }

    /** 指标由装配好的运行时真实产出（不另建探针）：两次运行、一次模型调用、实际计费 token、一次提交。 */
    private static void assertMetersRecordedRealExecution(MeterRegistry registry) {
        assertThat(registry.find(MicrometerAgentMetrics.RUN_TIMER).tag("status", "COMPLETED").tag("reused", "false").timer())
                .isNotNull().extracting(io.micrometer.core.instrument.Timer::count).isEqualTo(1L);
        assertThat(registry.find(MicrometerAgentMetrics.RUN_TIMER).tag("status", "COMPLETED").tag("reused", "true").timer())
                .isNotNull().extracting(io.micrometer.core.instrument.Timer::count).isEqualTo(1L);
        assertThat(registry.find(MicrometerAgentMetrics.MODEL_TIMER).tag("basis", "actual").timers())
                .isNotEmpty().extracting(io.micrometer.core.instrument.Timer::count).containsOnly(1L);
        assertThat(registry.find(MicrometerAgentMetrics.MODEL_TOKENS).counters())
                .singleElement().extracting(io.micrometer.core.instrument.Counter::count).isEqualTo(5.0);
        assertThat(registry.find(MicrometerAgentMetrics.COMMIT_TIMER).tag("outcome", "COMMITTED").timer()).isNotNull();
        assertThat(registry.find(MicrometerAgentMetrics.POOL_ACTIVE).gauges())
                .extracting(gauge -> gauge.getId().getTag("pool")).containsExactlyInAnyOrder("model", "source");
        assertThat(registry.find(MicrometerAgentMetrics.BUDGET_REJECTIONS).counters()).isEmpty();
        assertThat(registry.find(MicrometerAgentMetrics.TOOL_TIMER).timers()).isEmpty();
        assertThat(registry.getMeters()).allMatch(meter -> meter.getId().getName().startsWith("nebula.agent."));
    }

    private static AgentExecutionContext context() {
        var budget = new ExecutionBudget(new ExecutionBudget.Limits(4, 4, 4, 10000, 1000),
                new ExecutionBudget.Deadlines(60000, 90000, 120000, 1), () -> 0L);
        return new AgentExecutionContext(new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                Set.of("read"), Set.of(ToolCatalogSnapshot.DataClass.PUBLIC)), budget, new CancellationSignal(), Clock.systemUTC(), "trace");
    }

    private static AgentTaskBinding binding(AgentToolSource source) {
        var projector = mock(ToolResultProjector.class);
        when(projector.version()).thenReturn("v1");
        var descriptor = new ToolCatalogSnapshot.Descriptor("lookup", "local", "lookup_wire", "v1", true,
                Set.of("read"), ToolCatalogSnapshot.DataClass.PUBLIC, "v1", OBJECT, OBJECT, Map.of());
        var tool = new ToolBinding(descriptor, source, mock(ToolPlanner.class), projector,
                new ToolResultLimits(262144, 16384), Duration.ofSeconds(1));
        AgentTaskPolicy policy = new AgentTaskPolicy() {
            public TaskAssessment assess(AgentRunView run) {
                return new TaskAssessment("1.0", "FINALIZE", "FINALIZE", List.of(), List.of(), null);
            }
            public TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result) {
                throw new AssertionError("this task already has sufficient input and must not call a source");
            }
            public FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal) {
                var artifact = new Artifact("result", "RESULT", "1.0", Map.of("value", "neutral-result"), List.of(),
                        "COMPLETE", "2026-09-06T00:00:00Z");
                return new FinalizationResult("1.0", "COMPLETE", List.of(artifact), List.of(), List.of());
            }
            public TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason) {
                return new TerminalDecision("1.0", "FAILED", reason.name(), List.of(), List.of());
            }
        };
        return new AgentTaskBinding(new TaskPolicyVersion("neutral", "v1", "v1", "v1", "v1", "v1"), "UNDERSTAND",
                policy, (run, resolved, invocation) -> ToolDecision.allow(), List.of(tool),
                (run, assessment) -> List.of(ChatMessage.user("Return the registered result proposal.")),
                (request, context) -> new TaskUpdate("1.0", request.runId(), Map.of(), List.of(), List.of()),
                SchemaRegistry.compile(OBJECT), SchemaRegistry.compile(OBJECT), Map.of("RESULT:1.0", SchemaRegistry.compile(OBJECT)),
                ValidatedProposal.register("draft", "v1", OBJECT), new AgentModelProfile("test", "model", 100, 10000, Duration.ofSeconds(2)),
                0, Duration.ofMinutes(3), false);
    }

    private static final class TestStore implements AgentRunStore {
        volatile AgentRunSnapshot saved;
        public synchronized BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial, AgentExecutionContext context) {
            if (saved != null) return new BeginRunResult(BeginRunResult.Status.EXISTING, saved);
            saved = ProtocolCodec.readSnapshot(ProtocolCodec.write(initial));
            return new BeginRunResult(BeginRunResult.Status.CREATED, saved);
        }
        public synchronized CommitResult commit(String runId, long revision, AgentRunSnapshot next, AgentExecutionContext context) {
            if (saved.revision() != revision) return new CommitResult(CommitResult.Status.CONFLICT, saved);
            saved = ProtocolCodec.readSnapshot(ProtocolCodec.write(next));
            return new CommitResult(CommitResult.Status.COMMITTED, saved);
        }
        public Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) { return Optional.ofNullable(saved); }
    }
}
