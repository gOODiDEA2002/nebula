package io.nebula.verification;

import io.nebula.ai.rag.retriever.RetrievalResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static io.nebula.verification.CancellationResourceProbeTest.Cancellation;
import static io.nebula.verification.CancellationResourceProbeTest.Scope;
import static io.nebula.verification.ControlledRagProbe.*;
import static org.junit.jupiter.api.Assertions.*;

class ControlledRagProbeTest {
    private static final Capability PUBLIC = new Capability("visibility", Operator.EQ, ValueType.STRING);
    private static final List<Constraint> SCOPE = List.of(new Constraint(PUBLIC, List.of("PUBLIC")));

    @Test
    void rejectedSourceNeverEntersWorkerOrBudgetEvenWhenAnotherSourceFails() throws Exception {
        AtomicInteger entries = new AtomicInteger();
        try (var harness = new Harness()) {
            var blocked = binding("legacy", Set.of(), (q, k, scope, ctx) -> {
                entries.incrementAndGet();
                throw new AssertionError("范围拒绝的来源不得进入 fallback");
            });
            var failing = binding("allowed", Set.of(PUBLIC), (q, k, scope, ctx) -> {
                ctx.beforeRemote();
                throw new IllegalStateException("后端响应正文不得泄漏");
            });
            Result result = harness.query(List.of(blocked, failing), SCOPE, 2);
            assertEquals(List.of(Status.SCOPE_REJECTED, Status.FAILED), statuses(result));
            assertFalse(result.traces().getFirst().dispatched());
            assertEquals(ScopeCheck.REJECTED, result.traces().getFirst().scopeCheck());
            assertEquals("SOURCE_FAILURE", result.traces().getLast().errorCode());
            assertEquals(0, entries.get());
            assertEquals(1, harness.budget.snapshot().remote());
            assertEquals(0, harness.budget.snapshot().models());
            assertEquals(0, harness.cancellation.registered());
        }
    }

    @Test
    void allSourcesRejectedSubmitNothing() throws Exception {
        try (var harness = new Harness()) {
            Result result = harness.query(List.of(binding("old", Set.of(), (q, k, s, c) -> {
                throw new AssertionError("不应调用");
            })), SCOPE, 1);
            assertEquals(List.of(Status.SCOPE_REJECTED), statuses(result));
            assertTrue(result.references().isEmpty());
            assertEquals(0, harness.pool.getTaskCount());
            assertEquals(0, harness.budget.snapshot().remote());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    void vectorKeywordGraphEveryCapabilityCombinationUsesOnlyFrozenEligibleSet(int mask) throws Exception {
        try (var harness = new Harness()) {
            List<Binding> sources = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                String id = List.of("vector", "keyword", "graph").get(i);
                boolean eligible = (mask & (1 << i)) != 0;
                sources.add(binding(id, eligible ? Set.of(PUBLIC) : Set.of(), (query, topK, scope, ctx) -> {
                    assertTrue(eligible);
                    assertEquals("radar", query.getText());
                    assertEquals(SCOPE, scope);
                    assertThrows(UnsupportedOperationException.class, () -> scope.add(SCOPE.getFirst()));
                    ctx.beforeRemote();
                    return List.of(record("same-document", id));
                }));
            }
            Result result = harness.query(sources, SCOPE, 3);
            assertEquals(Integer.bitCount(mask), harness.budget.snapshot().remote());
            assertEquals(mask == 0 ? 0 : 1, result.references().size());
            if (mask != 0) {
                // 真实 RRF 按 ID 融合，trace 保留原检索路径而非把 hybrid 当业务来源。
                assertEquals("hybrid", result.references().getFirst().getSource());
                assertEquals(Integer.bitCount(mask) / 61.0, result.references().getFirst().getScore(), 1e-12);
            }
            for (int i = 0; i < 3; i++) {
                boolean allowed = (mask & (1 << i)) != 0;
                assertEquals(allowed ? Status.OK : Status.SCOPE_REJECTED, result.traces().get(i).status());
                assertEquals(allowed, result.traces().get(i).dispatched());
            }
            assertEquals(0, harness.budget.snapshot().reservedRemote());
        }
    }

    @ParameterizedTest
    @EnumSource(ValueType.class)
    void operatorAndValueTypeAreNotWeakenedToStringEquality(ValueType type) throws Exception {
        Object value = switch (type) {
            case STRING -> "PUBLIC";
            case BOOLEAN -> true;
            case NUMBER -> new BigDecimal("12.50");
        };
        var required = new Capability("visibility", Operator.IN, type);
        try (var harness = new Harness()) {
            Result result = harness.query(List.of(binding("string-eq-only", Set.of(PUBLIC), (q, k, s, c) -> {
                throw new AssertionError("不允许 IN 降级");
            })), List.of(new Constraint(required, List.of(value))), 1);
            assertEquals(List.of(Status.SCOPE_REJECTED), statuses(result));
            assertEquals(0, harness.pool.getTaskCount());
        }
    }

    @Test
    void registrationScopeAndCapabilitiesAreDefensivelyCopied() throws Exception {
        var values = new ArrayList<Object>(List.of("PUBLIC"));
        var required = new Constraint(PUBLIC, values);
        var capabilities = new HashSet<>(Set.of(PUBLIC));
        var source = binding("source", capabilities, (q, k, s, ctx) -> {
            assertEquals("PUBLIC", s.getFirst().values().getFirst());
            ctx.beforeRemote();
            return List.of();
        });
        values.set(0, "PRIVATE");
        capabilities.clear();
        try (var harness = new Harness()) {
            assertEquals(List.of(Status.EMPTY), statuses(harness.query(List.of(source), List.of(required), 1)));
        }
    }

    @Test
    void sameKeyButDifferentTypeOrKeyAliasCannotSatisfyRequiredScope() throws Exception {
        try (var harness = new Harness()) {
            for (Capability capability : List.of(new Capability("visibility", Operator.EQ, ValueType.BOOLEAN),
                    new Capability("visibility", Operator.EQ, ValueType.NUMBER),
                    new Capability("Visibility", Operator.EQ, ValueType.STRING))) {
                var source = binding("source", Set.of(capability), (q, k, s, c) -> { throw new AssertionError(); });
                assertEquals(List.of(Status.SCOPE_REJECTED), statuses(harness.query(List.of(source), SCOPE, 1)));
            }
            assertEquals(0, harness.pool.getTaskCount());
        }
    }

    @Test
    void acceptedTypedPredicatesReachSourceWithoutConversion() throws Exception {
        var bool = new Capability("published", Operator.EQ, ValueType.BOOLEAN);
        var number = new Capability("version", Operator.IN, ValueType.NUMBER);
        var typedScope = List.of(SCOPE.getFirst(), new Constraint(bool, List.of(true)),
                new Constraint(number, List.of(new BigDecimal("1.00"), new BigDecimal("2.00"))));
        try (var harness = new Harness()) {
            var source = binding("source", Set.of(PUBLIC, bool, number), (q, k, scope, ctx) -> {
                assertEquals(typedScope, scope);
                assertSame(Boolean.TRUE, scope.get(1).values().getFirst());
                assertEquals(new BigDecimal("1.00"), scope.getLast().values().getFirst());
                ctx.beforeRemote(); return List.of();
            });
            assertEquals(List.of(Status.EMPTY), statuses(harness.query(List.of(source), typedScope, 1)));
        }
    }

    @Test
    void invalidPredicateDoesNotPretendToBeUnsupportedSource() {
        assertThrows(IllegalArgumentException.class, () -> new Constraint(PUBLIC, List.of(true)));
        assertThrows(IllegalArgumentException.class, () -> new Constraint(PUBLIC, List.of("A", "B")));
        assertThrows(IllegalArgumentException.class, () -> new Constraint(PUBLIC, List.of()));
        assertThrows(NullPointerException.class, () -> new Constraint(PUBLIC, java.util.Arrays.asList((Object) null)));
        var numeric = new Capability("version", Operator.EQ, ValueType.NUMBER);
        assertThrows(IllegalArgumentException.class, () -> new Constraint(numeric, List.of(Double.NaN)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ragUsesExistingSdkToolManagerAndSameLedger(boolean scopeAllowed) throws Exception {
        try (var harness = new Harness()) {
            var run = new BudgetedSdkProbeTest.Harness(harness.budget, BudgetedSdkProbeTest.calls("lookup"),
                    BudgetedSdkProbeTest.answer("{\"answer\":\"supported\"}"));
            run.cost = new ExecutionBudget.Cost(2, 0, 0);
            var source = binding("vector", scopeAllowed ? Set.of(PUBLIC) : Set.of(), (q, k, s, ctx) -> {
                ctx.beforeRemote(); ctx.beforeRemote(); return List.of(record("document", "vector"));
            });
            var rag = new ControlledRagProbe(List.of(source));
            run.controlledSource = permit -> {
                Result result = rag.retrieve("radar", 2, SCOPE, harness.context(5_000_000_000L, permit));
                run.validEvidence = !result.references().isEmpty();
                // 此处只验证 SDK 中的配对结果/trace 传递，不宣称业务 Evidence 或报告语义已通过。
                return result.traces().getFirst().status().name();
            };
            run.execute();
            assertEquals(2, run.sdkModelCalls);
            assertEquals(2, harness.budget.snapshot().models());
            assertEquals(1, harness.budget.snapshot().tools());
            assertEquals(scopeAllowed ? 2 : 0, harness.budget.snapshot().remote());
            assertEquals(0, harness.budget.snapshot().reservedRemote());
            assertEquals(0, run.rawCalls);
            var replies = run.prompts.getLast().getInstructions().stream()
                    .filter(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance)
                    .map(org.springframework.ai.chat.messages.ToolResponseMessage.class::cast)
                    .flatMap(message -> message.getResponses().stream()).toList();
            assertEquals(1, replies.size());
            assertEquals("call-0", replies.getFirst().id());
            assertEquals(scopeAllowed ? "OK" : "SCOPE_REJECTED", replies.getFirst().responseData());
        }
    }

    @Test
    void healthyEmptyAndSourceFailureRemainDifferent() throws Exception {
        try (var harness = new Harness()) {
            var empty = binding("empty", Set.of(PUBLIC), (q, k, s, ctx) -> { ctx.beforeRemote(); return List.of(); });
            var error = binding("error", Set.of(PUBLIC), (q, k, s, ctx) -> { ctx.beforeRemote(); throw new RuntimeException(); });
            Result result = harness.query(List.of(empty, error), SCOPE, 2);
            assertEquals(List.of(Status.EMPTY, Status.FAILED), statuses(result));
            assertNull(result.traces().getFirst().errorCode());
            assertEquals("SOURCE_FAILURE", result.traces().getLast().errorCode());
            assertTrue(result.traces().stream().allMatch(Trace::dispatched));
            assertEquals(2, harness.budget.snapshot().remote());
        }
    }

    @Test
    void fusionDoesNotEraseConflictingSourceRecordsNeededByBusinessValidation() throws Exception {
        try (var harness = new Harness()) {
            var first = binding("vector", Set.of(PUBLIC), (q, k, s, ctx) -> {
                ctx.beforeRemote(); return List.of(record("same-document", "vector"));
            });
            var second = binding("keyword", Set.of(PUBLIC), (q, k, s, ctx) -> {
                ctx.beforeRemote();
                return List.of(RetrievalResult.builder().id("same-document").content("different excerpt")
                        .source("keyword").metadata(Map.of("contentVersion", "fixture-v2")).score(1).build());
            });
            Result result = harness.query(List.of(first, second), SCOPE, 2);
            assertEquals(1, result.references().size());
            assertEquals(2, result.routes().size());
            assertEquals("fixture-v1", result.routes().getFirst().records().getFirst().getMetadata().get("contentVersion"));
            assertEquals("fixture-v2", result.routes().getLast().records().getFirst().getMetadata().get("contentVersion"));
            assertNotEquals(result.routes().getFirst().records().getFirst().getContent(),
                    result.routes().getLast().records().getFirst().getContent());
        }
    }

    @Test
    void embeddedAndSearchAttemptsConsumeSameToolReservation() throws Exception {
        AtomicInteger sends = new AtomicInteger();
        try (var harness = new Harness()) {
            var source = binding("vector", Set.of(PUBLIC), (q, k, s, ctx) -> {
                ctx.beforeRemote(); sends.incrementAndGet();
                ctx.beforeRemote(); sends.incrementAndGet();
                return List.of(record("document", "vector"));
            });
            Result result = harness.query(List.of(source), SCOPE, 1);
            assertEquals(List.of(Status.FAILED), statuses(result));
            assertEquals("TOOL_PLAN_EXHAUSTED", result.traces().getFirst().errorCode());
            assertEquals(1, sends.get());
            assertEquals(1, result.traces().getFirst().attempts());
            assertTrue(result.references().isEmpty());
            assertEquals(1, harness.budget.snapshot().remote());
        }
    }

    @Test
    void enoughReservationRecordsBothAttemptsWithoutIncreasingToolCount() throws Exception {
        try (var harness = new Harness()) {
            var source = binding("vector", Set.of(PUBLIC), (q, k, s, ctx) -> {
                ctx.beforeRemote(); ctx.beforeRemote(); return List.of(record("document", "vector"));
            });
            Result result = harness.query(List.of(source), SCOPE, 2);
            assertEquals(2, result.traces().getFirst().attempts());
            assertEquals(2, harness.budget.snapshot().remote());
            assertEquals(1, harness.budget.snapshot().tools());
            assertEquals(0, harness.budget.snapshot().models());
            assertTrue(harness.budget.snapshot().finalReserved());
        }
    }

    @Test
    void totalDeadlineIsNotResetForNextSourceAndLateResultIsDropped() throws Exception {
        AtomicLong clock = new AtomicLong();
        try (var harness = new Harness(clock::get)) {
            var late = binding("late", Set.of(PUBLIC), (q, k, s, ctx) -> {
                ctx.beforeRemote();
                assertEquals(2_000_000_000L, ctx.remainingNanos());
                clock.set(5_000_000_000L);
                return List.of(record("late-document", "vector"));
            });
            var never = binding("next", Set.of(PUBLIC), (q, k, s, ctx) -> {
                throw new AssertionError("运行已截止");
            });
            Result result = harness.query(List.of(late, never), SCOPE, 2);
            assertEquals(List.of(Status.TIMED_OUT, Status.TIMED_OUT), statuses(result));
            assertTrue(result.references().isEmpty());
            assertTrue(result.traces().getFirst().dispatched());
            assertFalse(result.traces().getLast().dispatched());
            assertEquals(1, harness.budget.snapshot().remote());
            assertEquals(1, harness.pool.getTaskCount());
        }
    }

    @Test
    void cancellationClosesResourceAndPreventsFollowingSource() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        try (var harness = new Harness()) {
            var source = binding("first", Set.of(PUBLIC), (q, k, s, ctx) -> {
                try (var registration = ctx.onCancel(closed::incrementAndGet)) {
                    ctx.beforeRemote();
                    harness.cancellation.cancel();
                    return List.of(record("late", "vector"));
                }
            });
            var next = binding("second", Set.of(PUBLIC), (q, k, s, ctx) -> {
                throw new AssertionError("已取消不得分发");
            });
            Result result = harness.query(List.of(source, next), SCOPE, 2);
            assertEquals(List.of(Status.CANCELLED, Status.CANCELLED), statuses(result));
            assertTrue(result.references().isEmpty());
            assertEquals(1, closed.get());
            assertEquals(1, harness.budget.snapshot().remote());
            assertEquals(0, harness.cancellation.registered());
        }
    }

    @Test
    void sourceLocalDeadlineDoesNotCancelHealthySibling() throws Exception {
        AtomicLong clock = new AtomicLong();
        try (var harness = new Harness(clock::get)) {
            var late = binding("late", Set.of(PUBLIC), (q, k, s, ctx) -> {
                ctx.beforeRemote(); clock.set(2_000_000_000L); return List.of(record("late", "vector"));
            });
            var healthy = binding("healthy", Set.of(PUBLIC), (q, k, s, ctx) -> {
                assertEquals(2_000_000_000L, ctx.remainingNanos());
                ctx.beforeRemote(); return List.of(record("healthy", "keyword"));
            });
            Result result = harness.query(List.of(late, healthy), SCOPE, 2);
            assertEquals(List.of(Status.TIMED_OUT, Status.OK), statuses(result));
            assertEquals("healthy", result.references().getFirst().getId());
            assertFalse(harness.cancellation.cancelled);
            assertEquals(2, harness.budget.snapshot().remote());
        }
    }

    @Test
    void uncooperativeTimedOutSourceKeepsBoundedWorkerAndNextSourceIsRejected() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        AtomicInteger closed = new AtomicInteger();
        try (var harness = new Harness(Harness.relativeClock(), new SynchronousQueue<>())) {
            var slow = new Binding("slow", Set.of(PUBLIC), 1, 150, (q, k, s, ctx) -> {
                try (var registration = ctx.onCancel(closed::incrementAndGet)) {
                    ctx.beforeRemote();
                    entered.countDown();
                    while (release.getCount() != 0) {
                        try { release.await(); } catch (InterruptedException ignored) { /* 故障注入：来源不合作。 */ }
                    }
                    return List.of(record("late", "vector"));
                }
            });
            var next = binding("next", Set.of(PUBLIC), (q, k, s, ctx) -> { throw new AssertionError("无可用槽位"); });
            try {
                Result result = harness.query(List.of(slow, next), SCOPE, 2);
                assertEquals(0, entered.getCount());
                assertEquals(List.of(Status.TIMED_OUT, Status.FAILED), statuses(result));
                assertEquals("RESOURCE_REJECTED", result.traces().getLast().errorCode());
                assertFalse(result.traces().getLast().dispatched());
                assertTrue(result.references().isEmpty());
                assertEquals(1, closed.get());
                assertEquals(1, harness.budget.snapshot().remote());
                assertEquals(0, harness.budget.snapshot().reservedRemote());
            } finally { release.countDown(); }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancelled", "deadline", "interrupted"})
    void stoppedBeforeDispatchUsesZeroWorkers(String cause) throws Exception {
        try (var harness = new Harness()) {
            try (var permit = harness.budget.tool(new ExecutionBudget.Cost(1, 0, 0))) {
                long until = 5_000_000_000L;
                if (cause.equals("cancelled")) harness.cancellation.cancel();
                if (cause.equals("deadline")) until = 0;
                if (cause.equals("interrupted")) Thread.currentThread().interrupt();
                try {
                    Result result = new ControlledRagProbe(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
                        throw new AssertionError("不得启动");
                    }))).retrieve("radar", 2, SCOPE, harness.context(until, permit));
                    assertEquals(cause.equals("deadline") ? Status.TIMED_OUT : Status.CANCELLED,
                            result.traces().getFirst().status());
                    assertFalse(result.traces().getFirst().dispatched());
                    assertEquals(cause.equals("interrupted"), Thread.currentThread().isInterrupted());
                    assertEquals(0, harness.pool.getTaskCount());
                } finally { Thread.interrupted(); }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "null-record", "missing-id", "duplicate", "too-many", "unmetered"})
    void invalidOrUnmeteredSourceDoesNotBecomeEvidenceOrEmpty(String kind) throws Exception {
        try (var harness = new Harness()) {
            var source = binding("broken", Set.of(PUBLIC), (q, k, s, ctx) -> {
                if (!kind.equals("unmetered")) ctx.beforeRemote();
                return switch (kind) {
                    case "null" -> null;
                    case "null-record" -> java.util.Arrays.asList((RetrievalResult) null);
                    case "missing-id" -> List.of(record(null, "vector"));
                    case "duplicate" -> List.of(record("same", "vector"), record("same", "vector"));
                    case "too-many" -> List.of(record("1", "vector"), record("2", "vector"), record("3", "vector"));
                    default -> List.of();
                };
            });
            Result result = harness.query(List.of(source), SCOPE, 1);
            assertEquals(List.of(Status.FAILED), statuses(result));
            assertEquals(kind.equals("unmetered") ? "UNMETERED_SOURCE" : "INVALID_SOURCE_RESULT",
                    result.traces().getFirst().errorCode());
            assertTrue(result.references().isEmpty());
        }
    }

    private static Binding binding(String id, Set<Capability> capabilities, ControlledRetriever reader) {
        return new Binding(id, capabilities, 1, 2_000, reader);
    }

    private static RetrievalResult record(String id, String source) {
        return RetrievalResult.builder().id(id).content("source excerpt").source(source)
                .metadata(Map.of("contentVersion", "fixture-v1")).score(1).build();
    }

    private static List<Status> statuses(Result result) { return result.traces().stream().map(Trace::status).toList(); }

    private static final class Harness implements AutoCloseable {
        final ThreadPoolExecutor pool;
        final Cancellation cancellation = new Cancellation();
        final LongSupplier clock;
        final ExecutionBudget budget;

        Harness() { this(relativeClock()); }
        Harness(LongSupplier clock) { this(clock, new ArrayBlockingQueue<>(1)); }
        Harness(LongSupplier clock, BlockingQueue<Runnable> queue) {
            this.clock = clock;
            pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, queue, new ThreadPoolExecutor.AbortPolicy());
            budget = new ExecutionBudget(new ExecutionBudget.Limits(8, 64, 128, 10_000, 1_000),
                    new ExecutionBudget.Deadlines(5_000, 6_000, 7_000, 1), () -> clock.getAsLong() / 1_000_000);
        }
        Context context(long until, ExecutionBudget.ToolPermit permit) {
            return new Context(until, clock, cancellation, new Scope(pool, clock), permit::remoteAttempt);
        }
        Result query(List<Binding> bindings, List<Constraint> requiredScope, int remoteBound) {
            try (var permit = budget.tool(new ExecutionBudget.Cost(remoteBound, 0, 0))) {
                return new ControlledRagProbe(bindings).retrieve("  radar  ", 2, requiredScope,
                        context(budget.deadlines().execution() * 1_000_000, permit));
            }
        }
        @Override public void close() throws InterruptedException {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
        }
        private static LongSupplier relativeClock() {
            long origin = System.nanoTime();
            return () -> System.nanoTime() - origin;
        }
    }
}
