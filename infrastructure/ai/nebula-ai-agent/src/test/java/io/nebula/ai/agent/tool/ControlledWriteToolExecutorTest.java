package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.*;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ControlledWriteToolExecutorTest {
    private static final String BEFORE = "b".repeat(64);
    private static final String AFTER = "c".repeat(64);
    private static final Map<String, Object> SCHEMA = Map.of("type", "object", "additionalProperties", false);
    private static final Map<String, Object> INPUT = Map.of("type", "object", "additionalProperties", false,
            "properties", Map.of("changed", Map.of("type", "boolean")));

    @Test
    void controlledWriteRequiresAStoreAndLegacyExecuteCannotHideTheEffect() {
        try (var fixture = new Fixture()) {
            assertThatThrownBy(() -> new ToolExecutor(fixture.catalog, List.of(fixture.binding()), fixture.policy, fixture.pool))
                    .hasMessage("CONTROLLED_WRITE_STORE_REQUIRED");
            var executor = fixture.executor();
            assertThatThrownBy(() -> executor.execute(fixture.run, fixture.invocation(), Set.of("replace"), fixture.context))
                    .hasMessage("CONTROLLED_WRITE_OUTCOME_REQUIRED");
        }
    }

    @Test
    void prepareStoreFailurePreventsDispatch() {
        try (var fixture = new Fixture()) {
            fixture.store.failPrepare = true;
            var outcome = fixture.execute();

            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(outcome.effect()).isNull();
            assertThat(fixture.dispatches).hasValue(0);
        }
    }

    @Test
    void cancellationAfterPrepareConfirmsNotAppliedWithoutDispatch() throws Exception {
        try (var fixture = new Fixture(); var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var cancelled = new CountDownLatch(1);
            var release = new CompletableFuture<Void>();
            fixture.store.afterPrepare = () -> {
                fixture.context.cancellation().cancel();
                cancelled.countDown();
                release.join(); // 记录已落库，但 prepare 还未返回。
            };
            var pending = caller.submit(fixture::execute);
            try {
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> pending.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
            } finally {
                release.complete(null);
            }
            var outcome = pending.get(3, TimeUnit.SECONDS);

            assertThat(outcome.result().status()).isEqualTo("CANCELLED");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.NOT_APPLIED);
            assertThat(fixture.dispatches).hasValue(0);
            assertThat(fixture.store.records).singleElement().extracting(ToolEffectRecord::state)
                    .isEqualTo(ToolEffectState.NOT_APPLIED);
        }
    }

    @Test
    void projectionFailureRetainsAppliedEffectAndParallelBatchIsRejected() {
        try (var fixture = new Fixture()) {
            fixture.projectorFails = true;
            var outcome = fixture.execute();

            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.APPLIED);
            assertThat(fixture.dispatches).hasValue(1);
            assertThatThrownBy(() -> fixture.executor().executeBatchOutcomes(fixture.run,
                    List.of(fixture.invocation("second")), Set.of("replace"), fixture.context, true))
                    .hasMessage("CONTROLLED_WRITE_PARALLEL_NOT_SUPPORTED");
        }
    }

    @Test
    void sameAuthorizedOperationReusesAppliedEffectAndChangedInputConflicts() {
        try (var fixture = new Fixture()) {
            var executor = fixture.executor();
            var first = executor.executeOutcome(fixture.run, fixture.invocation("first", "{}"), Set.of("replace"), fixture.context);
            var replay = executor.executeOutcome(fixture.run, fixture.invocation("second", "{}"), Set.of("replace"), fixture.context);
            var conflict = executor.executeOutcome(fixture.run, fixture.invocation("third", "{\"changed\":true}"),
                    Set.of("replace"), fixture.context);

            assertThat(first.effect().state()).isEqualTo(ToolEffectState.APPLIED);
            assertThat(replay.effect()).isEqualTo(first.effect());
            assertThat(conflict.result().status()).isEqualTo("DENIED");
            assertThat(conflict.result().error().code()).isEqualTo("EFFECT_DIGEST_CONFLICT");
            assertThat(fixture.dispatches).hasValue(1);
            assertThat(fixture.preparations).hasValue(1);
            assertThat(fixture.leases).hasValue(3);
        }
    }

    @Test
    void existingPreparedAndUnknownAreNeverDispatchedAndSequentialBatchDuplicatesWriteOnce() {
        try (var fixture = new Fixture()) {
            fixture.seed(ToolEffectState.PREPARED);
            var prepared = fixture.executor().executeOutcome(fixture.run, fixture.invocation("prepared"), Set.of("replace"), fixture.context);
            assertThat(prepared.result().status()).isEqualTo("DENIED");
            assertThat(prepared.result().error().code()).isEqualTo("EFFECT_NOT_REPLAYABLE");
            assertThat(fixture.dispatches).hasValue(0);

            ToolEffectRecord current = fixture.store.records.getFirst();
            fixture.store.compareAndSet(fixture.owner(), current,
                    current.transition(ToolEffectState.UNKNOWN, null, "2026-09-18T00:00:02Z", "UNKNOWN"));
            var unknown = fixture.executor().executeOutcome(fixture.run, fixture.invocation("unknown"), Set.of("replace"), fixture.context);
            assertThat(unknown.result().error().code()).isEqualTo("EFFECT_UNKNOWN");
            assertThat(fixture.dispatches).hasValue(0);
        }

        try (var fixture = new Fixture()) {
            var outcomes = fixture.executor().executeBatchOutcomes(fixture.run,
                    List.of(fixture.invocation("batch-a"), fixture.invocation("batch-b")), Set.of("replace"), fixture.context, false);
            assertThat(outcomes).hasSize(2).allMatch(outcome -> outcome.effect().state() == ToolEffectState.APPLIED);
            assertThat(fixture.dispatches).hasValue(1);
        }
    }

    @Test
    void createdPrepareMustBeTheExactInitialRecordAndPersistedHashesCannotColludeWithSource() {
        try (var fixture = new Fixture()) {
            fixture.store.returnCreatedApplied = true;
            var outcome = fixture.execute();
            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(outcome.effect()).isNull();
            assertThat(fixture.dispatches).hasValue(0);
        }
        try (var fixture = new Fixture()) {
            fixture.tamperPersistedHashes = true;
            var outcome = fixture.execute();
            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.PREPARED);
            assertThat(fixture.dispatches).hasValue(1);
        }
    }

    @Test
    void timedOutWriterKeepsItsLeaseUntilTheRealWorkerExits() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.timeout = Duration.ofMillis(200);
            fixture.blockWriter = true;
            long started = System.nanoTime();
            var outcome = fixture.execute();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(outcome.result().status()).isEqualTo("TIMED_OUT");
            assertThat(elapsedMillis).isLessThan(500);
            assertThat(fixture.writerStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.leaseHeld).isTrue();
            fixture.writerRelease.countDown();
            assertThat(waitUntil(() -> !fixture.leaseHeld.get(), 1_000)).isTrue();
            assertThat(fixture.store.findByRunId(fixture.owner(), "run")).singleElement()
                    .extracting(ToolEffectRecord::state).isEqualTo(ToolEffectState.APPLIED);
        }
    }

    @Test
    void settlementStoreThatIgnoresInterruptStillReturnsWithinTheBound() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.timeout = Duration.ofMillis(200);
            fixture.store.blockFindNumber = 4;
            long started = System.nanoTime();
            var outcome = fixture.execute();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(outcome.result().status()).as("findCalls=%s", fixture.store.findCalls.get()).isEqualTo("OK");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.APPLIED);
            assertThat(elapsedMillis).isLessThan(500);
            assertThat(fixture.store.findBlocked.await(1, TimeUnit.SECONDS)).isTrue();
            fixture.store.findRelease.countDown();
        }
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static final class Fixture implements AutoCloseable {
        final ToolCatalogSnapshot.Descriptor descriptor = ToolCatalogSnapshot.Descriptor.controlledWrite(
                "replace", "replace.local", "replace_text", "v2", Set.of("write"),
                ToolCatalogSnapshot.DataClass.DELEGATED, "p2", INPUT,
                Map.of("type", "object", "properties", Map.of("label", Map.of("type", "string")),
                        "required", List.of("label"), "additionalProperties", false), Map.of());
        final ToolCatalogSnapshot.Identity identity = new ToolCatalogSnapshot.Identity("run", "app", "service", "user",
                "scope", Set.of("write"), Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        final ToolCatalogSnapshot catalog = new ToolCatalogSnapshot(identity, "v2", List.of(descriptor));
        final AtomicLong now = new AtomicLong();
        final ExecutionBudget budget = new ExecutionBudget(new ExecutionBudget.Limits(8, 64, 128, 10_000, 1_000),
                new ExecutionBudget.Deadlines(60_000, 90_000, 120_000, 1), now::get);
        final AgentExecutionContext context = new AgentExecutionContext(identity, budget, new CancellationSignal(), Clock.systemUTC(), "trace");
        final SourceExecutionPool pool = new SourceExecutionPool(1, 1);
        final RecordingStore store = new RecordingStore();
        final AtomicInteger dispatches = new AtomicInteger();
        final AtomicInteger preparations = new AtomicInteger();
        final AtomicInteger leases = new AtomicInteger();
        final AtomicBoolean leaseHeld = new AtomicBoolean();
        final CountDownLatch writerStarted = new CountDownLatch(1);
        final CountDownLatch writerRelease = new CountDownLatch(1);
        final AgentToolPolicy policy = (run, tool, call) -> ToolDecision.allow();
        final AgentRunView run;
        boolean projectorFails;
        boolean blockWriter;
        boolean tamperPersistedHashes;
        Duration timeout = Duration.ofSeconds(2);

        Fixture() {
            var request = new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", Map.of(),
                    AgentRunRequest.hash("task", "v1", Map.of(), null), null);
            run = new AgentRunView(new AgentRunSnapshot("2.0", "run", 0, "RUNNING", request,
                    new TaskPolicyVersion("task", "v1", "v2", "v1", "v1", "p2"), List.of(descriptor),
                    new AgentBudgetSnapshot(budget.limits(), budget.deadlines(), budget.snapshot(), 0, 2), "UPDATE",
                    Map.of(), List.of(), List.of(), "2026-09-18T00:03:00Z", "2026-09-18T00:02:00Z", 0, null));
        }

        ToolBinding binding() {
            ControlledWriteToolSource source = new ControlledWriteToolSource() {
                public <T> T withEffectLease(EffectAction<T> action) throws Exception {
                    leases.incrementAndGet(); leaseHeld.set(true);
                    try { return action.run(); } finally { leaseHeld.set(false); }
                }
                public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(descriptor)); }
                public ToolEffectPreparation prepareEffect(ToolInvocation invocation, AgentExecutionContext context) {
                    if (!leaseHeld.get()) throw new IllegalStateException("lease missing");
                    preparations.incrementAndGet();
                    return new ToolEffectPreparation("integration-guide.md", BEFORE, AFTER,
                            "2026-09-18T00:00:00Z");
                }
                public ToolExecutionOutcome invokePrepared(ToolInvocation invocation, ToolEffectRecord prepared,
                                                           ToolEffectOwnerKey owner, ToolEffectStore effects,
                                                           AgentExecutionContext context) {
                    if (!leaseHeld.get()) throw new IllegalStateException("lease missing");
                    dispatches.incrementAndGet();
                    if (blockWriter) {
                        writerStarted.countDown();
                        boolean released = false;
                        while (!released) {
                            try { released = writerRelease.await(10, TimeUnit.MILLISECONDS); }
                            catch (InterruptedException ignored) { /* 模拟不响应中断的外部写入。 */ }
                        }
                    }
                    var applied = tamperPersistedHashes
                            ? new ToolEffectRecord("2.0", prepared.ownerDigest(), prepared.operationId(), prepared.runId(),
                            prepared.toolId(), prepared.targetRef(), prepared.inputDigest(), "d".repeat(64), "e".repeat(64),
                            "e".repeat(64), ToolEffectState.APPLIED, prepared.revision() + 1,
                            "2026-09-18T00:00:01Z", null)
                            : prepared.transition(ToolEffectState.APPLIED, AFTER, "2026-09-18T00:00:01Z", null);
                    applied = effects.compareAndSet(owner, prepared, applied);
                    var result = success(invocation, context);
                    return new ToolExecutionOutcome(result, applied.reference());
                }
                public ToolExecutionOutcome inspectEffect(ToolInvocation invocation, String operationId,
                                                          ToolEffectOwnerKey owner, ToolEffectStore effects,
                                                          AgentExecutionContext context) {
                    if (!leaseHeld.get()) throw new IllegalStateException("lease missing");
                    var record = effects.findByOperationId(owner, operationId).orElseThrow();
                    return new ToolExecutionOutcome(success(invocation, context), record.reference());
                }
            };
            ToolResultProjector projector = new ToolResultProjector() {
                public String version() { return "p2"; }
                public ToolProjection project(AgentToolResult result, AgentExecutionContext context) {
                    if (projectorFails) throw new IllegalStateException("projection failed");
                    return new ToolProjection(result.modelView(), result.artifacts(), result.coverage());
                }
            };
            return new ToolBinding(descriptor, source,
                    (run, arguments, context) -> new ToolCallPlan(List.of("integration-guide.md"),
                            new ExecutionBudget.Cost(0, 0, 0), true), projector,
                    new ToolResultLimits(65_536, 16_384), timeout);
        }

        ToolInvocation invocation() { return invocation("call"); }
        ToolInvocation invocation(String id) { return invocation(id, "{}"); }
        ToolInvocation invocation(String id, String arguments) {
            return new ToolInvocation("run", id, "replace_text", "v2", arguments);
        }
        ToolExecutor executor() { return new ToolExecutor(catalog, List.of(binding()), policy, pool, store); }
        ToolExecutionOutcome execute() { return executor().executeOutcome(run, invocation(), Set.of("replace"), context); }
        ToolEffectOwnerKey owner() { return ToolEffectOwnerKey.from(identity); }
        void seed(ToolEffectState state) {
            String digest = io.nebula.ai.agent.schema.ProtocolJson.fingerprint(Map.of(), io.nebula.ai.agent.schema.ProtocolJson.MAX_PAYLOAD_BYTES);
            String material = String.join("\n", owner().digest(), "run", "replace", "integration-guide.md");
            String operation = java.util.UUID.nameUUIDFromBytes(material.getBytes(StandardCharsets.UTF_8)).toString();
            var intent = new ToolEffectIntent("2.0", owner().digest(), operation, "run", "replace", "integration-guide.md",
                    digest, BEFORE, AFTER, "2026-09-18T00:00:00Z");
            ToolEffectRecord record = store.prepare(owner(), intent).record();
            if (state == ToolEffectState.UNKNOWN) store.compareAndSet(owner(), record,
                    record.transition(state, null, "2026-09-18T00:00:01Z", "UNKNOWN"));
        }
        public void close() { context.close(); pool.close(); }

        private AgentToolResult success(ToolInvocation invocation, AgentExecutionContext context) {
            var usage = context.toolPermit().usage();
            return new AgentToolResult("1.0", invocation.runId(), invocation.invocationId(), "replace", "OK",
                    Map.of("label", "updated"), List.of(),
                    new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage("integration-guide.md",
                            "FOUND", true, 1, "NONE", null))),
                    new ToolUsage(usage.remoteRequests(), usage.modelCalls(), usage.chargedTokens(), usage.estimatedAttempts()),
                    List.of(new SourceTrace("trace", "file", "replace.local", "PASSED", true, "OK", 1, 0,
                            "KNOWN", "1", null, null)), null);
        }
    }

    private static final class RecordingStore implements ToolEffectStore {
        final List<ToolEffectRecord> records = new ArrayList<>();
        boolean failPrepare;
        boolean returnCreatedApplied;
        int blockFindNumber = -1;
        final AtomicInteger findCalls = new AtomicInteger();
        final CountDownLatch findBlocked = new CountDownLatch(1);
        final CountDownLatch findRelease = new CountDownLatch(1);
        Runnable afterPrepare = () -> { };

        public synchronized ToolEffectPrepareResult prepare(ToolEffectOwnerKey owner, ToolEffectIntent intent) {
            requireOwner(owner, intent.ownerDigest());
            if (failPrepare) throw new IllegalStateException("store failed");
            var existing = findByOperationId(owner, intent.operationId());
            if (existing.isPresent()) {
                if (!existing.get().inputDigest().equals(intent.inputDigest())) throw new IllegalArgumentException("EFFECT_DIGEST_CONFLICT");
                return new ToolEffectPrepareResult(existing.get(), false);
            }
            var prepared = intent.prepared();
            ToolEffectRecord returned = returnCreatedApplied
                    ? prepared.transition(ToolEffectState.APPLIED, prepared.intendedAfterHash(),
                    "2026-09-18T00:00:01Z", null) : prepared;
            records.add(returned); afterPrepare.run();
            return new ToolEffectPrepareResult(returned, true);
        }

        public synchronized ToolEffectRecord compareAndSet(ToolEffectOwnerKey owner, ToolEffectRecord expected, ToolEffectRecord update) {
            requireOwner(owner, expected.ownerDigest()); requireOwner(owner, update.ownerDigest());
            int index = records.indexOf(expected);
            if (index < 0 || update.revision() != expected.revision() + 1
                    || !update.operationId().equals(expected.operationId())
                    || !update.inputDigest().equals(expected.inputDigest())) throw new IllegalStateException("EFFECT_CAS_CONFLICT");
            records.set(index, update); return update;
        }
        public synchronized Optional<ToolEffectRecord> findByOperationId(ToolEffectOwnerKey owner, String operationId) {
            if (findCalls.incrementAndGet() == blockFindNumber) {
                findBlocked.countDown();
                boolean released = false;
                while (!released) {
                    try { released = findRelease.await(10, TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) { /* 模拟不响应中断的持久层。 */ }
                }
            }
            return records.stream().filter(record -> record.ownerDigest().equals(owner.digest())
                    && record.operationId().equals(operationId)).findFirst();
        }
        public synchronized List<ToolEffectRecord> findByRunId(ToolEffectOwnerKey owner, String runId) {
            return records.stream().filter(record -> record.ownerDigest().equals(owner.digest())
                    && record.runId().equals(runId)).toList();
        }

        private static void requireOwner(ToolEffectOwnerKey owner, String digest) {
            if (!owner.digest().equals(digest)) throw new IllegalArgumentException("EFFECT_OWNER_MISMATCH");
        }
    }
}
