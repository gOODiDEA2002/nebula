package io.nebula.examples.agent;

import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.api.AgentEventSink;
import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.api.AgentRecoveryPolicyResolver;
import io.nebula.ai.agent.api.AgentRecoveryStore;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.api.AgentTaskResolver;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.CancellationSignal;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.autoconfigure.ai.AgentAutoConfiguration;
import io.nebula.examples.agent.port.CharacterModelInputMeter;
import io.nebula.examples.agent.port.DeterministicModelGateway;
import io.nebula.examples.agent.port.DocQaRecoveryPolicyResolver;
import io.nebula.examples.agent.port.DocQaTaskResolver;
import io.nebula.examples.agent.port.InMemoryAttemptLedger;
import io.nebula.examples.agent.port.InMemoryRecoveryStore;
import io.nebula.examples.agent.port.InMemoryRunStore;
import io.nebula.examples.agent.port.RecordingEventSink;
import io.nebula.examples.agent.task.DocQaTask;
import io.nebula.examples.agent.tool.DocumentLibrary;
import io.nebula.examples.agent.tool.DocumentLookup;
import io.nebula.examples.agent.tool.DocumentLookupSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 测试夹具：把示例的八个端口装配成一个可运行的上下文。
 *
 * <p>刻意走 {@link AgentAutoConfiguration} 的自动装配路径，这样测试同时覆盖「端口齐不齐」这一项准入检查。
 * 缺端口与重复端口的实测差别见 {@code AgentExampleWiringTest}。</p>
 *
 * <p>预算时钟由 {@link #now} 控制，不用 {@code System::nanoTime}：真实挂钟起点不为零时，
 * 相对毫秒表达的截止线一开始就已经过期。</p>
 */
final class ExampleFixture {
    /** 固定的运行起点，便于断言租约与总截止。 */
    static final Instant BASE = Instant.parse("2026-09-08T00:00:00Z");

    final AtomicLong now = new AtomicLong();
    final DocumentLibrary library = DocumentLibrary.sample();
    final DocumentLookupSource source = new DocumentLookupSource(library);
    final DeterministicModelGateway gateway = new DeterministicModelGateway();
    final InMemoryRunStore store = new InMemoryRunStore();
    final RecordingEventSink events = new RecordingEventSink();
    final InMemoryAttemptLedger ledger = new InMemoryAttemptLedger();
    final AtomicLong storageOffsetMillis = new AtomicLong();
    final InMemoryRecoveryStore recoveryStore =
            new InMemoryRecoveryStore(store, () -> BASE.plusMillis(storageOffsetMillis.get()));
    final Clock clock = Clock.fixed(BASE, ZoneOffset.UTC);

    /** 默认预算：额度足够跑完一次「取证 + 收敛」，同时留出可断言的计数空间。 */
    ExecutionBudget budget() {
        return new ExecutionBudget(new ExecutionBudget.Limits(8, 8, 8, 1_000_000, 200_000),
                new ExecutionBudget.Deadlines(60_000, 90_000, 120_000, 1), now::get);
    }

    AgentExecutionContext context(String runId) {
        var identity = new ToolCatalogSnapshot.Identity(runId, "example-app", "example-service", "user-1",
                "scope-digest-1", Set.of(DocumentLookup.SCOPE),
                Set.of(ToolCatalogSnapshot.DataClass.PUBLIC, ToolCatalogSnapshot.DataClass.DELEGATED));
        return new AgentExecutionContext(identity, budget(), new CancellationSignal(), clock, "trace-" + runId);
    }

    static AgentRunRequest request(String runId, String collection, String documentRef) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("question", "年假需要提前几天申请？");
        input.put("collection", collection);
        input.put("documentRef", documentRef);
        String hash = AgentRunRequest.hash(DocQaTask.TASK_ID, DocQaTask.TASK_VERSION, input, null);
        return new AgentRunRequest("1.0", runId, "session-1", "message-1",
                DocQaTask.TASK_ID, DocQaTask.TASK_VERSION, input, hash, null);
    }

    /** 默认装配：运行存储直接用 {@link InMemoryRunStore}。 */
    ApplicationContextRunner runner() {
        return runner(store);
    }

    /** 允许替换运行存储，用于演示「提交冲突后由恢复流程收尾」。 */
    ApplicationContextRunner runner(AgentRunStore runStore) {
        return runnerWithoutRunStore().withBean(AgentRunStore.class, () -> runStore);
    }

    /** 只接七个端口（缺 {@link AgentRunStore}），用于演示准入检查。 */
    ApplicationContextRunner runnerWithoutRunStore() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .withPropertyValues("nebula.ai.agent.enabled=true")
                .withBean(AgentTaskResolver.class, () -> new DocQaTaskResolver(source, clock))
                .withBean(AgentModelGateway.class, () -> gateway)
                .withBean(ModelInputMeter.class, () -> new CharacterModelInputMeter(512))
                .withBean(AgentRecoveryStore.class, () -> recoveryStore)
                .withBean(AgentRecoveryPolicyResolver.class, DocQaRecoveryPolicyResolver::new)
                .withBean(AgentEventSink.class, () -> events)
                .withBean(AgentAttemptLedger.class, () -> ledger);
    }
}
