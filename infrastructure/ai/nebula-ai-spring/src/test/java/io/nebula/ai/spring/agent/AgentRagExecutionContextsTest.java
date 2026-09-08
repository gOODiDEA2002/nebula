package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.internal.BoundedCallScope;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.CancellationSignal;
import io.nebula.ai.agent.tool.*;
import io.nebula.ai.rag.evidence.*;
import io.nebula.ai.rag.fusion.RrfFusionStrategy;
import io.nebula.ai.rag.pipeline.HybridRetrievalEngine;
import io.nebula.ai.rag.retriever.RetrievalResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.nebula.ai.rag.evidence.RagScope.*;
import static io.nebula.ai.rag.evidence.RetrievalTrace.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static io.nebula.ai.spring.agent.SpringAiAgentRuntimeTest.draft;
import static io.nebula.ai.spring.agent.SpringAiAgentRuntimeTest.tool;

/** 正式 Agent 许可、取消、有界池及 SDK 消费测试；不复制 probe 的执行资源实现。 */
class AgentRagExecutionContextsTest {
    static final Capability PUBLIC = new Capability("visibility", Operator.EQ, ValueType.STRING);
    static final List<Constraint> SCOPE = List.of(new Constraint(PUBLIC, List.of("PUBLIC")));
    static final RagResultLimits LIMITS = new RagResultLimits(16_384, 65_536);

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void embeddingAndSearchSpendTheSameToolPermit(int allowance) {
        try (var h = new Harness(); var permit = h.budget.tool(new ExecutionBudget.Cost(allowance, 0, 0));
             var child = h.root.forTool(permit, h.root.cancellation())) {
            var sent = new AtomicInteger();
            var source = source("vector", 1_000, (q, k, s, c) -> {
                c.beforeRemote(); sent.incrementAndGet();
                c.beforeRemote(); sent.incrementAndGet();
                return List.of(hit("id"));
            });
            var result = query(List.of(source), AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool));
            assertThat(sent).hasValue(allowance);
            assertThat(h.budget.snapshot().remote()).isEqualTo(allowance);
            assertThat(permit.usage().remoteRequests()).isEqualTo(allowance);
            assertThat(h.budget.snapshot().models()).isZero();
            assertThat(h.budget.snapshot().finalReserved()).isTrue();
            assertThat(result.traces().getFirst().status()).isEqualTo(allowance == 2 ? OK : FAILED);
            if (allowance == 1) assertThat(result.traces().getFirst().errorCode()).isEqualTo("TOOL_PLAN_EXHAUSTED");
        }
    }

    @Test void bridgeCannotBeCreatedWithoutARealToolPermit() {
        try (var h = new Harness()) {
            assertThatThrownBy(() -> AgentRagExecutionContexts.create(h.root, SCOPE, LIMITS, h.pool))
                    .hasMessage("TOOL_PERMIT_REQUIRED");
            assertThat(h.budget.snapshot().remote()).isZero(); assertThat(h.pool.active()).isZero();
        }
    }

    @Test void rejectedScopeSendsNothingAndReleasesUnusedReservation() {
        try (var h = new Harness()) {
            try (var permit = h.budget.tool(new ExecutionBudget.Cost(2, 0, 0));
                 var child = h.root.forTool(permit, h.root.cancellation())) {
                var denied = new RagSourceBinding("denied", Set.of(), 1, 1_000, 1_024, Set.of(),
                        (q, k, s, c) -> { throw new AssertionError(); });
                var result = query(List.of(denied), AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool));
                assertThat(result.traces().getFirst().status()).isEqualTo(SCOPE_REJECTED);
                assertThat(h.budget.snapshot().remote()).isZero();
                assertThat(h.pool.active()).isZero(); assertThat(h.pool.queued()).isZero();
            }
            assertThat(h.budget.snapshot().reservedRemote()).isZero();
            assertThat(h.root.cancellation().registered()).isEqualTo(1); // 只有根上下文的预算取消注册。
        }
    }

    @Test void localTimeoutClosesSourceAndHealthySiblingCanStillRun() {
        var closed = new CountDownLatch(1); var stopped = new CountDownLatch(1);
        try (var h = new Harness(2, 2); var permit = h.budget.tool(new ExecutionBudget.Cost(2, 0, 0));
             var child = h.root.forTool(permit, h.root.cancellation())) {
            // 同上：来源忽略中断，让「超时关闭资源」由取消回调唯一决定，不与来源自身的注销抢跑。
            var slow = source("slow", 150, (q, k, s, c) -> {
                try (var registration = c.onCancel(closed::countDown)) {
                    c.beforeRemote();
                    while (closed.getCount() != 0) {
                        try { closed.await(); } catch (InterruptedException ignored) { /* 明确故障注入：来源忽略中断。 */ }
                    }
                    return List.of(hit("late"));
                } finally { stopped.countDown(); }
            });
            var healthy = source("healthy", 1_000, (q, k, s, c) -> { c.beforeRemote(); return List.of(hit("healthy")); });
            var result = query(List.of(slow, healthy), AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool));
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(TIMED_OUT, OK);
            assertThat(result.references()).extracting(RagEvidence::id).containsExactly("healthy");
            assertThat(h.root.cancellation().isCancelled()).isFalse();
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
        finally { closed.countDown(); }
    }

    @Test void uncooperativeTimedOutSourceDoesNotCauseUnboundedReplacementThreads() throws Exception {
        var release = new CountDownLatch(1); var entered = new CountDownLatch(1); var closed = new AtomicInteger();
        try (var h = new Harness(1, 0); var permit = h.budget.tool(new ExecutionBudget.Cost(2, 0, 0));
             var child = h.root.forTool(permit, h.root.cancellation())) {
            var source = source("stuck", 150, (q, k, s, c) -> {
                try (var registration = c.onCancel(closed::incrementAndGet)) {
                    c.beforeRemote(); entered.countDown();
                    while (release.getCount() != 0) {
                        try { release.await(); } catch (InterruptedException ignored) { /* 明确故障注入：来源忽略中断。 */ }
                    }
                    return List.of(hit("late"));
                }
            });
            var next = source("next", 1_000, (q, k, s, c) -> { throw new AssertionError("池已满"); });
            try {
                var result = query(List.of(source, next), AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool));
                assertThat(entered.getCount()).isZero(); assertThat(closed).hasValue(1);
                assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(TIMED_OUT, FAILED);
                assertThat(result.traces().getLast().errorCode()).isEqualTo("RESOURCE_REJECTED");
                assertThat(result.traces().getLast().dispatched()).isFalse();
                assertThat(h.pool.active()).isEqualTo(1); assertThat(result.references()).isEmpty();
                assertThat(h.budget.snapshot().remote()).isEqualTo(1);
            } finally { release.countDown(); }
        }
    }

    @Test void parentCancellationClosesResourceAndRejectsLateValueAndNextSource() throws Exception {
        var entered = new CountDownLatch(1); var closed = new CountDownLatch(1);
        try (var h = new Harness(); var permit = h.budget.tool(new ExecutionBudget.Cost(2, 0, 0));
             var child = h.root.forTool(permit, h.root.cancellation())) {
            var context = AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool);
            // 来源故意忽略中断：取消会先让 BoundedCallScope 中断执行线程，若来源被中断唤醒并退出
            // try-with-resources，它自己的 close() 会注销回调（那是另一条合法清理路径，观测不到框架保证）。
            // 只有不合作的来源才能让「取消回调关闭资源」成为唯一且稳定的可观测事实。
            var source = source("waiting", 2_000, (q, k, s, c) -> {
                try (var registration = c.onCancel(closed::countDown)) {
                    c.beforeRemote(); entered.countDown();
                    while (closed.getCount() != 0) {
                        try { closed.await(); } catch (InterruptedException ignored) { /* 明确故障注入：来源忽略中断。 */ }
                    }
                    return List.of(hit("late"));
                }
            });
            var next = source("next", 1_000, (q, k, s, c) -> { throw new AssertionError(); });
            var task = new FutureTask<>(() -> query(List.of(source, next), context));
            Thread.ofVirtual().start(task);
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue(); h.root.cancellation().cancel();
                var result = task.get(2, TimeUnit.SECONDS);
                assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(CANCELLED, CANCELLED);
                assertThat(result.references()).isEmpty(); assertThat(h.budget.snapshot().remote()).isEqualTo(1);
            } finally { closed.countDown(); h.root.cancellation().cancel(); task.cancel(true); }
        }
    }

    @Test void closedPoolIsAnObservableFailureNotEmpty() {
        try (var h = new Harness(); var permit = h.budget.tool(new ExecutionBudget.Cost(1, 0, 0));
             var child = h.root.forTool(permit, h.root.cancellation())) {
            h.pool.close();
            var result = query(List.of(source("source", 1_000, (q, k, s, c) -> { throw new AssertionError(); })),
                    AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool));
            assertThat(result.traces().getFirst().status()).isEqualTo(FAILED);
            assertThat(result.traces().getFirst().errorCode()).isEqualTo("RESOURCE_REJECTED");
            assertThat(h.budget.snapshot().remote()).isZero();
        }
    }

    @Test void nestedRagUsesDedicatedBoundedPoolWhileOuterToolIsOccupied() throws Exception {
        // 内层池给 1 个排队位：来源与融合共用同一个内层池，队列为 0 时融合提交会撞上刚跑完的来源线程
        // 归位前的 SynchronousQueue 交接窗口，被 AbortPolicy 拒成 FUSION_FAILURE（有界池的既定行为，
        // 见模块已知限制）。本例验的是内外两层池互不占用，并发上限仍是 1，不放宽被测约束。
        try (var h = new Harness(1, 1); var outer = new SourceExecutionPool(1, 0);
             var permit = h.budget.tool(new ExecutionBudget.Cost(1, 0, 0))) {
            var scope = new BoundedCallScope(outer, System::nanoTime);
            // 本例验的是内外两层线程池互不占用，不是时限本身；截止时间放宽到 30 秒，免得机器繁忙时被测成超时。
            var result = scope.call(h.root.cancellation(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30), local -> {
                try (var child = h.root.forTool(permit, local)) {
                    return query(List.of(source("source", 1_000, (q, k, s, c) -> {
                        assertThat(outer.active()).isEqualTo(1); c.beforeRemote(); return List.of(hit("id"));
                    })), AgentRagExecutionContexts.create(child, SCOPE, LIMITS, h.pool));
                }
            });
            // 先看这一路的状态，再看融合结果：源内断言失败会被记成 FAILED，
            // 只断言 references 会把它误读成「没检索到」；失败信息里带上 traces 与融合错误码，便于定位偶发。
            assertThat(result.traces().getFirst().status()).isEqualTo(OK);
            assertThat(result.references()).as("traces=%s fusion=%s remote=%s", result.traces(), result.fusionErrorCode(), h.budget.snapshot().remote()).hasSize(1);
            assertThat(h.budget.snapshot().remote()).isEqualTo(1);
            assertThat(outer.isShutdown()).isFalse(); assertThat(h.pool.isShutdown()).isFalse();
        }
    }

    @Test void realSdkToolRoundConsumesRagThroughSameLedgerAndPersistsBeforeFinalization() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture(); var ragPool = new SourceExecutionPool(1, 2)) {
            var original = f.binding().tools().getFirst();
            var observed = new AtomicReference<RagEvidenceResult>();
            f.toolOverride = new ToolBinding(original.descriptor(), new AgentToolSource() {
                @Override public ToolCatalogFragment discover() { return original.source().discover(); }
                @Override public AgentToolResult invoke(ToolInvocation call, AgentExecutionContext context) {
                    var result = query(List.of(source("vector", 1_000, (q, k, s, c) -> {
                        c.beforeRemote(); c.beforeRemote(); return List.of(hit("document"));
                    })), AgentRagExecutionContexts.create(context, SCOPE, LIMITS, ragPool));
                    observed.set(result);
                    assertThat(result.fusionErrorCode()).isNull(); assertThat(result.references()).hasSize(1);
                    var used = context.toolPermit().usage();
                    return new AgentToolResult("1.0", call.runId(), call.invocationId(), "lookup", "OK",
                            Map.of("value", result.references().getFirst().content()), List.of(),
                            new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage("subject", "FOUND", true, 1, "NONE", null))),
                            new ToolUsage(used.remoteRequests(), used.modelCalls(), used.chargedTokens(), used.estimatedAttempts()),
                            List.of(new SourceTrace("trace", "vector", "local", "PASSED", true, "OK", 1, 0, "UNKNOWN", null, null, null)), null);
                }
            }, (run, args, ctx) -> new ToolCallPlan(List.of("subject"), new ExecutionBudget.Cost(2, 0, 0), true),
                    original.projector(), original.limits(), original.timeout());
            f.responses.add(tool("call", "lookup_wire", "{}")); f.responses.add(draft("accept"));
            var result = f.execute().snapshot();
            assertThat(result.status()).isEqualTo("COMPLETED");
            assertThat(result.budget().counters().remote()).isEqualTo(2);
            assertThat(result.budget().counters().models()).isEqualTo(2);
            assertThat(result.budget().counters().tools()).isEqualTo(1);
            assertThat(observed.get().traces().getFirst().attempts()).isEqualTo(2);
            assertThat(f.store.commits).anyMatch(s -> s.status().equals("RUNNING") && s.budget().counters().remote() == 2);
            assertThat(f.modelCalls).isEqualTo(2);
            assertThat(ragPool.isShutdown()).isFalse();
        }
    }

    private static RagSourceBinding source(String id, long timeout, RagSourceBinding.Retriever reader) {
        return new RagSourceBinding(id, Set.of(PUBLIC), 1, timeout, 16_384, Set.of("version"), reader);
    }
    private static RetrievalResult hit(String id) {
        return RetrievalResult.builder().id(id).content("controlled excerpt").score(1).source("vector")
                .metadata(Map.of("version", "test-v1")).build();
    }
    private static RagEvidenceResult query(List<RagSourceBinding> sources, RagExecutionContext context) {
        return new HybridRetrievalEngine(sources, new RrfFusionStrategy()).retrieveEvidence(new RagEvidenceQuery("radar", 2), context);
    }

    private static final class Harness implements AutoCloseable {
        final long origin = System.nanoTime();
        final ExecutionBudget budget = new ExecutionBudget(new ExecutionBudget.Limits(8, 64, 128, 10_000, 1_000),
                new ExecutionBudget.Deadlines(5_000, 6_000, 7_000, 1), () -> (System.nanoTime() - origin) / 1_000_000);
        final AgentExecutionContext root = new AgentExecutionContext(new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                Set.of("read"), Set.of(ToolCatalogSnapshot.DataClass.PUBLIC)), budget, new CancellationSignal(), Clock.systemUTC(), "trace");
        final SourceExecutionPool pool;
        Harness() { this(1, 2); }
        Harness(int workers, int queued) { pool = new SourceExecutionPool(workers, queued); }
        @Override public void close() { pool.close(); root.close(); }
    }
}
