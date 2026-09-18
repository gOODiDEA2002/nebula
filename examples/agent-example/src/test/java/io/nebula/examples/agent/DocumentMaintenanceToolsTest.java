package io.nebula.examples.agent;

import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.support.*;
import io.nebula.examples.agent.task.DocumentMaintenanceTask;
import io.nebula.examples.agent.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentMaintenanceToolsTest {
    @TempDir Path temp;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-18T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void appliesOneExactChangeThenReadVerifiesEffectAndReplayDoesNotWriteAgain() throws Exception {
        try (Fixture fixture = fixture("normal", DocumentFaults.NONE)) {
            var before = fixture.workspace.read(ExampleWorkspace.DOCUMENT);
            fixture.acceptEvidence(before.contentHash(), before.content());
            var applied = fixture.execute(DocumentMaintenanceToolCatalog.REPLACE, "write-1", Map.of(
                    "path", ExampleWorkspace.DOCUMENT, "oldText", "当前依赖：Atlas SDK 1.4.0",
                    "newText", "当前依赖：Atlas SDK 1.4.2", "expectedHash", before.contentHash(),
                    "releaseRef", ReleaseCatalog.LATEST_STABLE_1_REF));
            assertThat(applied.result().status()).isEqualTo("OK");
            assertThat(applied.effect().state()).isEqualTo(ToolEffectState.APPLIED);
            assertThat(fixture.workspace.read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.2").doesNotContain("Atlas SDK 1.4.0");

            fixture.execute(DocumentMaintenanceToolCatalog.READ, "read-after", Map.of("path", ExampleWorkspace.DOCUMENT));
            assertThat(fixture.effects.findByRunId(fixture.owner, "run")).singleElement()
                    .extracting(ToolEffectRecord::state).isEqualTo(ToolEffectState.VERIFIED);

            var replay = fixture.execute(DocumentMaintenanceToolCatalog.REPLACE, "write-2", Map.of(
                    "path", ExampleWorkspace.DOCUMENT, "oldText", "当前依赖：Atlas SDK 1.4.0",
                    "newText", "当前依赖：Atlas SDK 1.4.2", "expectedHash", before.contentHash(),
                    "releaseRef", ReleaseCatalog.LATEST_STABLE_1_REF));
            assertThat(replay.result().status()).isEqualTo("OK");
            assertThat(replay.effect().state()).isEqualTo(ToolEffectState.VERIFIED);
        }
    }

    @Test
    void hashConflictAndMultipleMatchesDoNotWrite() throws Exception {
        try (Fixture fixture = fixture("reject", DocumentFaults.NONE)) {
            byte[] original = Files.readAllBytes(fixture.workspace.document());
            fixture.acceptEvidence("0".repeat(64), fixture.workspace.read(ExampleWorkspace.DOCUMENT).content());
            var conflict = fixture.execute(DocumentMaintenanceToolCatalog.REPLACE, "conflict", Map.of(
                    "path", ExampleWorkspace.DOCUMENT, "oldText", "当前依赖：Atlas SDK 1.4.0", "newText", "当前依赖：Atlas SDK 1.4.2",
                    "expectedHash", "0".repeat(64), "releaseRef", ReleaseCatalog.LATEST_STABLE_1_REF));
            assertThat(conflict.result().status()).isEqualTo("FAILED");
            assertThat(Files.readAllBytes(fixture.workspace.document())).isEqualTo(original);
            assertThat(fixture.effects.findByRunId(fixture.owner, "run")).isEmpty();

            String duplicated = fixture.workspace.read(ExampleWorkspace.DOCUMENT).content() + "当前依赖：Atlas SDK 1.4.0\n";
            fixture.workspace.withExclusiveLock(() -> { fixture.workspace.atomicReplace(ExampleWorkspace.sha256(original), duplicated.getBytes(java.nio.charset.StandardCharsets.UTF_8)); return null; });
            var current = fixture.workspace.read(ExampleWorkspace.DOCUMENT);
            fixture.acceptEvidence(current.contentHash(), current.content());
            var multiple = fixture.execute(DocumentMaintenanceToolCatalog.REPLACE, "multiple", Map.of(
                    "path", ExampleWorkspace.DOCUMENT, "oldText", "当前依赖：Atlas SDK 1.4.0", "newText", "当前依赖：Atlas SDK 1.4.2",
                    "expectedHash", current.contentHash(), "releaseRef", ReleaseCatalog.LATEST_STABLE_1_REF));
            assertThat(multiple.result().status()).isEqualTo("DENIED");
            assertThat(fixture.workspace.read(ExampleWorkspace.DOCUMENT).bytes()).isEqualTo(current.bytes());
        }
    }

    @Test
    void tempFailureLeavesOriginalAndRenameReceiptFailureIsReconciledWithoutReplay() throws Exception {
        DocumentFaults tempFailure = new DocumentFaults() { @Override public void beforeTempWrite() { throw new IllegalStateException("temp failed"); } };
        try (Fixture fixture = fixture("temp", tempFailure)) {
            var before = fixture.workspace.read(ExampleWorkspace.DOCUMENT);
            fixture.acceptEvidence(before.contentHash(), before.content());
            var outcome = fixture.replace(before);
            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(fixture.workspace.read(ExampleWorkspace.DOCUMENT).bytes()).isEqualTo(before.bytes());
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.UNKNOWN);
        }

        DocumentFaults receiptFailure = new DocumentFaults() { @Override public void afterRenameBeforeAppliedSave() { throw new IllegalStateException("receipt failed"); } };
        try (Fixture fixture = fixture("rename", receiptFailure)) {
            var before = fixture.workspace.read(ExampleWorkspace.DOCUMENT);
            fixture.acceptEvidence(before.contentHash(), before.content());
            var outcome = fixture.replace(before);
            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.UNKNOWN);
            assertThat(fixture.workspace.read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.2");
            var restarted = new LocalToolEffectStore(fixture.workspace.stateDirectory().resolve("effects"));
            var reconciled = EffectReconciler.reconcile(fixture.workspace, restarted, fixture.owner, "run", CLOCK);
            assertThat(reconciled).singleElement().extracting(ToolEffectRecord::state).isEqualTo(ToolEffectState.APPLIED);
        }
    }

    @Test
    void policyRejectsSearchForAProductOutsideTheAcceptedInput() {
        try (Fixture fixture = fixture("wrong-search", DocumentFaults.NONE)) {
            var outcome = fixture.execute(DocumentMaintenanceToolCatalog.SEARCH, "search", Map.of(
                    "product", "Nebula SDK", "major", 1, "channel", "stable"));
            assertThat(outcome.result().status()).isEqualTo("DENIED");
            assertThat(outcome.result().error().code()).isEqualTo("CALL_POLICY_DENIED");
        }
    }

    @Test
    void reconcileClassifiesBeforeAfterOtherAndUnreadableWithoutRewritingTheDocument() throws Exception {
        assertReconcile("before", "before", ToolEffectState.NOT_APPLIED);
        assertReconcile("after", "after", ToolEffectState.APPLIED);
        assertReconcile("other", "other", ToolEffectState.UNKNOWN);
        assertReconcile("unreadable", "unreadable", ToolEffectState.UNKNOWN);
    }

    @Test
    void activeWorkspaceWriterMakesReconcileBusyUntilTheWriterActuallyExits() throws Exception {
        var workspace = ExampleWorkspace.initialize(temp, "busy");
        var store = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
        var identity = new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                Set.of(DocumentMaintenanceToolCatalog.READ_SCOPE, DocumentMaintenanceToolCatalog.WRITE_SCOPE),
                Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var owner = ToolEffectOwnerKey.from(identity); var before = workspace.read(ExampleWorkspace.DOCUMENT);
        byte[] intended = workspace.encode(before, before.content().replace("1.4.0", "1.4.2"));
        store.prepare(owner, new ToolEffectIntent("2.0", owner.digest(), "operation-busy", "run", "replace_text",
                ExampleWorkspace.DOCUMENT, "a".repeat(64), before.contentHash(), ExampleWorkspace.sha256(intended),
                "2026-09-18T00:00:00Z"));
        var held = new CountDownLatch(1); var release = new CountDownLatch(1);
        Thread writer = Thread.ofVirtual().start(() -> workspace.withExclusiveLock(() -> {
            held.countDown();
            try { release.await(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return null;
        }));
        assertThat(held.await(1, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> EffectReconciler.reconcile(workspace, store, owner, "run", CLOCK))
                .hasMessage("WORKSPACE_BUSY");
        release.countDown(); writer.join();
        assertThat(EffectReconciler.reconcile(workspace, store, owner, "run", CLOCK)).singleElement()
                .extracting(ToolEffectRecord::state).isEqualTo(ToolEffectState.NOT_APPLIED);
    }

    @Test
    void postWriteProjectionReadAndCancellationFailuresKeepBytesAndEffectTruth() {
        DocumentFaults projection = new DocumentFaults() {
            @Override public void beforeProjection() { throw new IllegalStateException("projection failed"); }
        };
        try (Fixture fixture = fixture("projection", projection)) {
            var before = fixture.workspace.read(ExampleWorkspace.DOCUMENT); fixture.acceptEvidence(before.contentHash(), before.content());
            var outcome = fixture.replace(before);
            assertThat(outcome.result().status()).isEqualTo("FAILED");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.APPLIED);
            assertThat(fixture.workspace.read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.2");
        }

        DocumentFaults readFailure = new DocumentFaults() {
            @Override public void beforeReadVerification() { throw new IllegalStateException("read failed"); }
        };
        try (Fixture fixture = fixture("read-failure", readFailure)) {
            var before = fixture.workspace.read(ExampleWorkspace.DOCUMENT); fixture.acceptEvidence(before.contentHash(), before.content());
            assertThat(fixture.replace(before).effect().state()).isEqualTo(ToolEffectState.APPLIED);
            var read = fixture.execute(DocumentMaintenanceToolCatalog.READ, "verify", Map.of("path", ExampleWorkspace.DOCUMENT));
            assertThat(read.result().status()).isEqualTo("FAILED");
            assertThat(fixture.effects.findByRunId(fixture.owner, "run")).singleElement()
                    .extracting(ToolEffectRecord::state).isEqualTo(ToolEffectState.APPLIED);
        }

        var cancel = new AtomicReference<Runnable>();
        try (Fixture fixture = fixture("cancel-after-write", new DocumentFaults() {
            @Override public void afterRenameBeforeAppliedSave() { cancel.get().run(); }
        })) {
            cancel.set(fixture.context.cancellation()::cancel);
            var before = fixture.workspace.read(ExampleWorkspace.DOCUMENT); fixture.acceptEvidence(before.contentHash(), before.content());
            var outcome = fixture.replace(before);
            assertThat(outcome.result().status()).isEqualTo("CANCELLED");
            assertThat(fixture.workspace.read(ExampleWorkspace.DOCUMENT).content()).contains("Atlas SDK 1.4.2");
            assertThat(outcome.effect().state()).isEqualTo(ToolEffectState.UNKNOWN);
        }
    }

    private void assertReconcile(String session, String documentState, ToolEffectState expected) throws Exception {
        var workspace = ExampleWorkspace.initialize(temp, "reconcile-" + session);
        var store = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
        var identity = new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                Set.of(DocumentMaintenanceToolCatalog.READ_SCOPE, DocumentMaintenanceToolCatalog.WRITE_SCOPE),
                Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var owner = ToolEffectOwnerKey.from(identity);
        var before = workspace.read(ExampleWorkspace.DOCUMENT);
        byte[] intended = workspace.encode(before, before.content().replace("Atlas SDK 1.4.0", "Atlas SDK 1.4.2"));
        var intent = new ToolEffectIntent("2.0", owner.digest(), "operation-" + session, "run", "replace_text",
                ExampleWorkspace.DOCUMENT, "a".repeat(64), before.contentHash(), ExampleWorkspace.sha256(intended),
                "2026-09-18T00:00:00Z");
        store.prepare(owner, intent);
        if (documentState.equals("after")) {
            workspace.withExclusiveLock(() -> { workspace.atomicReplace(before.contentHash(), intended); return null; });
        } else if (documentState.equals("other")) {
            byte[] other = workspace.encode(before, before.content() + "其他变更\n");
            workspace.withExclusiveLock(() -> { workspace.atomicReplace(before.contentHash(), other); return null; });
        } else if (documentState.equals("unreadable")) {
            Files.delete(workspace.document());
        }
        byte[] unchanged = Files.exists(workspace.document()) ? Files.readAllBytes(workspace.document()) : null;
        var reconciled = EffectReconciler.reconcile(workspace, store, owner, "run", CLOCK);
        assertThat(reconciled).singleElement().extracting(ToolEffectRecord::state).isEqualTo(expected);
        if (unchanged == null) assertThat(workspace.document()).doesNotExist();
        else assertThat(Files.readAllBytes(workspace.document())).isEqualTo(unchanged);
    }

    private Fixture fixture(String session, DocumentFaults faults) { return new Fixture(ExampleWorkspace.initialize(temp, session), faults); }

    private static final class Fixture implements AutoCloseable {
        final ExampleWorkspace workspace; final LocalToolEffectStore effects; final ToolEffectOwnerKey owner;
        final AgentExecutionContext context; final SourceExecutionPool pool; final ToolExecutor executor; AgentRunView run;
        Fixture(ExampleWorkspace workspace, DocumentFaults faults) {
            this.workspace = workspace; effects = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
            var identity = new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                    Set.of(DocumentMaintenanceToolCatalog.READ_SCOPE, DocumentMaintenanceToolCatalog.WRITE_SCOPE),
                    Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
            owner = ToolEffectOwnerKey.from(identity);
            var budget = new ExecutionBudget(new ExecutionBudget.Limits(16, 32, 32, 2_000_000, 500_000),
                    new ExecutionBudget.Deadlines(60_000, 90_000, 120_000, 1), new AtomicLong()::get);
            context = new AgentExecutionContext(identity, budget, new CancellationSignal(), CLOCK, "trace");
            var profile = new AgentModelProfile("test", "test", 512, 100_000, Duration.ofSeconds(5), 0);
            var binding = DocumentMaintenanceTask.binding(workspace, effects, CLOCK, profile, faults);
            var catalog = new ToolCatalogSnapshot(identity, DocumentMaintenanceToolCatalog.REVISION,
                    binding.tools().stream().map(ToolBinding::descriptor).toList());
            pool = new SourceExecutionPool(2, 8);
            executor = new ToolExecutor(catalog, binding.tools(), binding.toolPolicy(), pool, effects);
            Map<String, Object> input = Map.of("instruction", "请更新", "mode", "apply", "explicitModification", true, "product", "Atlas SDK",
                    "path", ExampleWorkspace.DOCUMENT);
            var request = new AgentRunRequest("1.0", "run", "session", "message", DocumentMaintenanceTask.TASK_ID,
                    DocumentMaintenanceTask.TASK_VERSION, input,
                    AgentRunRequest.hash(DocumentMaintenanceTask.TASK_ID, DocumentMaintenanceTask.TASK_VERSION, input, null), null);
            run = new AgentRunView(new AgentRunSnapshot("2.0", "run", 0, "RUNNING", request, binding.version(),
                    catalog.descriptors(), new AgentBudgetSnapshot(budget.limits(), budget.deadlines(), budget.snapshot(), 0, 2),
                    "GATHER", Map.of("searchSeen", false, "readSeen", false, "lastToolStatus", "NONE"), List.of(), List.of(),
                    "2026-09-18T00:10:00Z", "2026-09-18T00:02:00Z", 0, null));
        }
        void acceptEvidence(String documentHash, String documentContent) {
            var snapshot = run.snapshot();
            var state = new LinkedHashMap<String, Object>(snapshot.state());
            state.put("searchSeen", true); state.put("readSeen", true); state.put("releaseFound", true);
            state.put("releaseRef", ReleaseCatalog.LATEST_STABLE_1_REF); state.put("targetVersion", "1.4.2");
            state.put("documentHash", documentHash); state.put("documentContent", documentContent);
            run = new AgentRunView(new AgentRunSnapshot(snapshot.schemaVersion(), snapshot.runId(), snapshot.revision(),
                    snapshot.status(), snapshot.request(), snapshot.policy(), snapshot.catalog(), snapshot.budget(), snapshot.phase(),
                    state, snapshot.artifacts(), snapshot.entities(), snapshot.leaseUntil(), snapshot.runDeadline(),
                    snapshot.eventSequence(), snapshot.reasonCode()));
        }
        ToolExecutionOutcome execute(String wire, String id, Map<String, Object> args) {
            return executor.executeOutcome(run, new ToolInvocation("run", id, wire, DocumentMaintenanceToolCatalog.REVISION,
                    io.nebula.ai.agent.schema.ProtocolJson.write(args)), Set.of(DocumentMaintenanceToolCatalog.SEARCH,
                    DocumentMaintenanceToolCatalog.READ, DocumentMaintenanceToolCatalog.REPLACE), context);
        }
        ToolExecutionOutcome replace(ExampleWorkspace.DocumentSnapshot before) {
            return execute(DocumentMaintenanceToolCatalog.REPLACE, "write", Map.of("path", ExampleWorkspace.DOCUMENT,
                    "oldText", "当前依赖：Atlas SDK 1.4.0", "newText", "当前依赖：Atlas SDK 1.4.2",
                    "expectedHash", before.contentHash(), "releaseRef", ReleaseCatalog.LATEST_STABLE_1_REF));
        }
        public void close() { context.close(); pool.close(); }
    }
}
