package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ActiveGenerationTest {
    final Source source = new Source();
    final Repository repo = new Repository();
    final Store a = new Store("a");
    final Store b = new Store("b");

    @Test
    void reusedSourceObjectGetsAFreshHashPerRunWithoutChangingTheSource() {
        var doc = new SourceDocument("d", "v1", "markdown");
        var src = mock(DocumentSource.class);
        when(src.name()).thenReturn("src");
        when(src.snapshot()).thenReturn(List.of(doc));
        a.prepare("docs");
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null,
                List.of(a.sinkFor("docs")), repo, new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("src"));
        assertThat(pipeline.run(src).getAdded()).isOne();
        doc.setContent("v2");
        assertThat(pipeline.run(src).getUpdated()).isOne();
        assertThat(pipeline.run(src).getUpdated()).isZero();
        assertThat(a.writes).isEqualTo(2);
        assertThat(a.stores.get("docs")).containsEntry("d#0", "v2");
        assertThat(doc.getContentHash()).isNull();

        doc.setContentHash("source-defined");
        doc.setMetadata(new LinkedHashMap<>(Map.of("field", "original")));
        var copy = IndexPlanner.readSnapshot(src, "src").getFirst();
        copy.getMetadata().put("field", "changed");
        assertThat(doc.getMetadata()).containsEntry("field", "original");
        assertThat(pipeline.run(src).getUpdated()).isOne();
        assertThat(repo.load("src").get("d").getContentHash()).isEqualTo("source-defined");
    }

    @Test
    void failedRebuildAndResumeLeaveBlankSourceHashIntact() {
        var doc = new SourceDocument("d", "v1", "markdown");
        doc.setContentHash(" ");
        var src = mock(DocumentSource.class);
        when(src.name()).thenReturn("src");
        when(src.snapshot()).thenReturn(List.of(doc));
        var rebuild = new ReindexPipeline(src, List.of(a.target(), b.target()), repo,
                new IndexPlanner(), List.of(new MarkdownStructureParser()), null, 2, true, IndexTargetPolicy.legacy("src"));
        b.failIngest = true;
        assertThat(rebuild.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_INDEX);
        assertThat(doc.getContentHash()).isEqualTo(" ");
        b.failIngest = false;
        assertThat(rebuild.reindex().isSuccessful()).isTrue();
        assertThat(doc.getContentHash()).isEqualTo(" ");
        assertThat(a.writes).isOne();
        assertThat(b.data(1)).containsEntry("d#0", "v1");
    }

    @Test
    void incrementalReadsAndWritesOnlyTheActivePhysicalGeneration() {
        assertThat(rebuild().isSuccessful()).isTrue();
        source.text = "second";
        assertThat(rebuild().isSuccessful()).isTrue();
        source.text = "updated";
        assertThat(increment().getUpdated()).isOne();
        for (Store s : List.of(a, b)) {
            assertThat(s.data(1)).containsEntry("d#0", "first");
            assertThat(s.data(2)).containsEntry("d#0", "updated");
        }
        source.text = null;
        assertThat(increment().getDeleted()).isOne();
        assertThat(increment().getDeleted()).isZero();
        for (Store s : List.of(a, b)) {
            assertThat(s.data(1)).hasSize(1);
            assertThat(s.data(2)).isEmpty();
        }
        assertThat(repo.load("src@g2")).isEmpty();
        assertThat(repo.load("src@g1")).containsKey("d");
        assertThat(repo.load("src")).isEmpty();
    }

    @Test
    void secondSwitchAppliedBeforeExceptionRollsBackBothInReverseOrder() {
        assertThat(rebuild().isSuccessful()).isTrue();
        b.throwAfterSwitch = true;
        var failure = rebuild();
        assertThat(failure.isSuccessful()).isFalse();
        assertThat(failure.getRolledBack()).containsExactly("b", "a");
        assertThat(a.current).isEqualTo("a-g1");
        assertThat(b.current).isEqualTo("b-g1");
        assertThat(rebuild().getGeneration()).isEqualTo(2);
    }

    @Test
    void silentSwitchFailureIsDetectedByReadBack() {
        rebuild();
        b.ignoreSwitch = true;
        ReindexReport report = rebuild();
        assertThat(report.isSuccessful()).isFalse();
        assertThat(a.current).isEqualTo("a-g1");
        assertThat(repo.load("src#generation").get("src").getGeneration()).isOne();
    }

    @Test
    void failedActivationStopsIncrementAndPreventsReingestIntoLiveTarget() {
        assertThat(rebuild().isSuccessful()).isTrue();
        repo.failActivation = true;
        source.text = "second";
        var report = rebuild();
        assertThat(report.isSuccessful()).isFalse();
        assertThat(report.getManualInterventionHint()).isNotBlank();
        source.text = "do not write";
        assertThatThrownBy(this::increment).isInstanceOf(IllegalStateException.class);
        assertThat(rebuild().isSuccessful()).isFalse();
        assertThat(a.data(2)).containsEntry("d#0", "second");
        assertThat(b.data(1)).containsEntry("d#0", "first");
    }

    @Test
    void uncertainActivationAcknowledgementRequiresMatchingDurableState() {
        repo.loseAcknowledgement = true;
        assertThat(rebuild().isSuccessful()).isTrue();
        source.text = null;
        assertThat(increment().getDeleted()).isOne();
    }

    @Test
    void aliasDriftBlocksBothPathsBeforeWriting() {
        rebuild();
        a.current = "another";
        source.text = null;
        assertThatThrownBy(this::increment).isInstanceOf(IllegalStateException.class).hasMessageContaining("another");
        assertThat(rebuild().isSuccessful()).isFalse();
        assertThat(b.data(1)).hasSize(1);
        assertThat(b.stores).hasSize(1);
    }

    @Test
    void lostSwitchCheckpointCannotPublishTheNewGeneration() {
        assertThat(rebuild().isSuccessful()).isTrue();
        repo.dropSwitching = true;
        source.text = "second";
        var report = rebuild();
        assertThat(report.isSuccessful()).isFalse();
        assertThat(report.getSwitched()).isEmpty();
        assertThat(a.current).isEqualTo("a-g1");
        assertThat(b.current).isEqualTo("b-g1");
        assertThat(repo.load("src#generation").get("src").getGeneration()).isOne();
        repo.dropSwitching = false;
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(a.current).isEqualTo("a-g2");
    }

    @Test
    void bothUnexpectedDestinationsAreReportedAndPartialRollbackPausesWrites() {
        assertThat(rebuild().isSuccessful()).isTrue();
        source.text = "second";
        a.rejectRollback = true;
        b.throwAfterSwitch = true;
        var report = rebuild();
        assertThat(report.getFailureStage()).isEqualTo(ReindexReport.STAGE_ROLLBACK);
        assertThat(a.current).isEqualTo("a-g2");
        assertThat(b.current).isEqualTo("b-g1");
        assertThatThrownBy(this::increment).hasMessageContaining("a-g2");
        b.current = "other-b";
        assertThatThrownBy(this::increment).hasMessageContaining("a-g2").hasMessageContaining("other-b");
        assertThat(b.data(1)).containsEntry("d#0", "first");
    }

    @Test
    void legacyGenerationIsBoundOnlyAfterCheckingAllAliases() {
        assertThat(rebuild().isSuccessful()).isTrue();
        var legacy = new DocIndexState("src");
        legacy.setGeneration(1);
        legacy.setContentHash("0");
        repo.save("src#generation", legacy);
        source.text = null;
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null,
                List.of(a, b), repo, new IndexPlanner(), List.of(a.target(), b.target()), IndexTargetPolicy.legacy("src"));
        b.current = "wrong";
        assertThatThrownBy(() -> pipeline.run(source)).hasMessageContaining("wrong");
        assertThat(repo.load("src#generation").get("src").getBinding()).isNull();
        b.current = "b-g1";
        assertThat(pipeline.run(source).getDeleted()).isOne();
        assertThat(repo.load("src#generation").get("src").getBinding().targets()).containsOnlyKeys("a", "b");
        assertThat(a.data(1)).isEmpty();
        assertThat(b.data(1)).isEmpty();
    }

    @Test
    void invalidSourceNamesCannotReadOrMutateAnyPartition() {
        assertThat(rebuild().isSuccessful()).isTrue();
        var repository = spy(repo);
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null,
                List.of(a.sinkFor(a.current), b.sinkFor(b.current)), repository, new IndexPlanner(), List.of(),
                IndexTargetPolicy.legacy("src"));
        for (String name : new String[]{null, "  ", "src@g1", "src@g0001", "src#generation", "old\n@g42"}) {
            var conflict = mock(DocumentSource.class);
            when(conflict.name()).thenReturn(name);
            assertThatThrownBy(() -> pipeline.run(conflict)).isInstanceOf(IllegalArgumentException.class);
            var report = new ReindexPipeline(conflict, List.of(a.target(), b.target()), repository,
                    new IndexPlanner(), List.of(new MarkdownStructureParser()), null, 2, true,
                IndexTargetPolicy.legacy("src")).reindex();
            assertThat(report.getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
            verify(conflict, never()).snapshot();
        }
        verifyNoInteractions(repository);
        assertThat(repo.load("src@g1")).containsOnlyKeys("d");
        assertThat(a.data(1)).containsOnlyKeys("d#0");
        assertThat(b.data(1)).containsOnlyKeys("d#0");
    }

    @Test
    void activePartitionOwnedByAnotherSourceStopsIncrementBeforeDeletion() {
        assertThat(rebuild().isSuccessful()).isTrue();
        repo.save("src@g1#generation", new DocIndexState("src@g1"));
        source.text = null;
        assertThatThrownBy(this::increment).isInstanceOf(IllegalStateException.class).hasMessageContaining("src@g1");
        assertThat(a.data(1)).containsOnlyKeys("d#0");
        assertThat(b.data(1)).containsOnlyKeys("d#0");
        assertThat(repo.load("src@g1")).containsOnlyKeys("d");
        repo.remove("src@g1#generation", "src@g1");
        assertThat(increment().getDeleted()).isOne();
    }

    @Test
    void eachRunPinsTheValidatedSourceNameAcrossAllCheckpoints() {
        var changing = mock(DocumentSource.class);
        String name = "src#tag@gX";
        when(changing.name()).thenReturn(name, name, name + "@g1");
        when(changing.snapshot()).thenReturn(source.snapshot()).thenReturn(List.of());
        var report = new ReindexPipeline(changing, List.of(a.target(), b.target()), repo,
                new IndexPlanner(), List.of(new MarkdownStructureParser()), null, 2, true,
                IndexTargetPolicy.legacy(name)).reindex();
        assertThat(report.isSuccessful()).isTrue();
        assertThat(repo.load(name + "@g1")).containsOnlyKeys("d");
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null,
                List.of(a, b), repo, new IndexPlanner(), List.of(), IndexTargetPolicy.legacy(name));
        assertThat(pipeline.run(changing).getDeleted()).isOne();
        verify(changing, times(2)).name();
        assertThatThrownBy(() -> pipeline.run(changing)).isInstanceOf(IllegalArgumentException.class);
        verify(changing, times(2)).snapshot();
    }

    @Test
    void invalidDocumentsRejectTheEntireSnapshotBeforeAnyMutation() {
        assertThat(rebuild().isSuccessful()).isTrue();
        repo.save("src@g1", new DocIndexState("absent"));
        var repository = spy(repo);
        var store = spy(a);
        var other = spy(b);
        var docs = new ArrayList<>(List.of(new SourceDocument("d", "changed", "markdown"),
                new SourceDocument(" new ", "new", "markdown")));
        var snapshot = new DocumentSource() {
            public String name() { return "src"; }
            public List<SourceDocument> snapshot() { return docs; }
        };
        var planner = new IndexPlanner();
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null, List.of(store, other),
                repository, planner, List.of(store.target(), other.target()), IndexTargetPolicy.legacy("src"));
        var reindex = new ReindexPipeline(snapshot, List.of(store.target(), other.target()), repository, planner,
                List.of(new MarkdownStructureParser()), null, 2, true, IndexTargetPolicy.legacy("src"));
        clearInvocations(repository, store, other);
        for (var bad : new SourceDocument[]{null, new SourceDocument(null, "x", "markdown"),
                new SourceDocument("", "x", "markdown"), new SourceDocument("  ", "x", "markdown")}) {
            for (int i = 0; i < 3; ++i) {
                docs.add(i, bad);
                String location = "位置 " + (i + 1);
                assertThatThrownBy(() -> pipeline.run(snapshot)).isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("src").hasMessageContaining(location);
                assertThatThrownBy(() -> planner.plan(docs, Map.of(), Set.of()))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(location);
                assertThat(reindex.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
                docs.remove(i);
            }
        }
        verify(repository, never()).save(any(), any());
        verify(repository, never()).remove(any(), any());
        verify(repository, never()).removePartition(any());
        verifyNoInteractions(store, other);
        assertThat(repository.load("src@g1")).containsOnlyKeys("d", "absent");
        assertThat(pipeline.run(snapshot).getFailed()).isZero();
        assertThat(repository.load("src@g1")).containsOnlyKeys("d", " new ");
        docs.clear();
        assertThat(pipeline.run(snapshot).getDeleted()).isEqualTo(2);
    }

    @Test
    void invalidSnapshotCannotResumeAnUnfinishedGeneration() {
        b.failCreation = true;
        assertThat(rebuild().isSuccessful()).isFalse();
        b.failCreation = false;
        var bad = new DocumentSource() {
            public String name() { return "src"; }
            public List<SourceDocument> snapshot() { return List.of(new SourceDocument(" ", "bad", "markdown")); }
        };
        var report = new ReindexPipeline(bad, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                List.of(new MarkdownStructureParser()), null, 2, true, IndexTargetPolicy.legacy("src")).reindex();
        assertThat(report.getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.data(1)).isEmpty();
        assertThat(b.stores).isEmpty();
        assertThat(a.current).isNull();
        assertThat(b.current).isNull();
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(a.data(1)).containsEntry("d#0", "first");
        assertThat(b.data(1)).containsEntry("d#0", "first");
    }

    @Test
    void duplicateIdsAbortBothPathsBeforeMutatingAnyBackend() {
        assertThat(rebuild().isSuccessful()).isTrue();
        var first = new SourceDocument("d", "changed", "markdown");
        var other = new SourceDocument("other", "new", "markdown");
        repo.save("src@g1", new DocIndexState("absent"));
        for (var last : List.of(first, new SourceDocument("d", "different", "markdown"))) {
            var docs = List.of(first, other, last);
            var bad = new DocumentSource() {
                public String name() { return "src"; }
                public List<SourceDocument> snapshot() { return docs; }
            };
            var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null, List.of(a, b), repo,
                    new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("src"));
            assertThatThrownBy(() -> pipeline.run(bad)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("src").hasMessageContaining("d").hasMessageContaining("1")
                    .hasMessageContaining("3");
            assertThatThrownBy(() -> new IndexPlanner().plan(docs, Map.of(), java.util.Set.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            var failed = new ReindexPipeline(bad, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                    List.of(new MarkdownStructureParser()), null, 2, true, IndexTargetPolicy.legacy("src")).reindex();
            assertThat(failed.isSuccessful()).isFalse();
            for (Store store : List.of(a, b)) {
                assertThat(store.stores).hasSize(1);
                assertThat(store.data(1)).containsOnlyKeys("d#0").containsEntry("d#0", "first");
            }
            assertThat(repo.load("src@g1")).containsOnlyKeys("d", "absent");
            assertThat(repo.load("src#generation").get("src").getContentHash()).isEqualTo("0");
        }
        source.text = "corrected";
        assertThat(increment().getUpdated()).isOne();
        source.text = null;
        assertThat(increment().getDeleted()).isOne();
        assertThat(a.data(1)).isEmpty();
        assertThat(b.data(1)).isEmpty();
    }

    @Test
    void emptySnapshotCannotAdoptAnExistingTargetOrOrphanProgress() {
        source.text = null;
        b.prepare("b-g1");
        b.data(1).put("stale", "old");
        assertThat(rebuild().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(b.data(1)).containsEntry("stale", "old");
        assertThat(a.stores).isEmpty();
        assertThat(repo.load("src#generation")).isEmpty();
        b.stores.clear();
        repo.save("src@g1", new DocIndexState("orphan"));
        assertThat(rebuild().isSuccessful()).isFalse();
        assertThat(repo.load("src@g1")).containsKey("orphan");
        assertThat(repo.load("src#generation")).isEmpty();
        assertThat(a.stores).isEmpty();
    }

    @Test
    void onlyVerifiedCreationCanBeResumedAfterRestart() {
        b.failCreation = true;
        assertThat(rebuild().isSuccessful()).isFalse();
        assertThat(a.data(1)).isEmpty();
        assertThat(repo.load("src#generation").get("src").getSchemaVersion()).isEqualTo(4);
        b.failCreation = false;
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(a.data(1)).containsEntry("d#0", "first");
        a.loseReply = true;
        assertThat(rebuild().isSuccessful()).isFalse();
        a.loseReply = false;
        assertThat(rebuild().getManualInterventionHint()).contains("a-g2");
        assertThat(a.current).isEqualTo("a-g1");
        assertThat(b.data(2)).isNull();
    }

    @Test
    void missingConfirmedTargetCannotBeRecreatedEvenBeforeIngest() {
        b.failCreation = true;
        assertThat(rebuild().isSuccessful()).isFalse();
        b.failCreation = false;
        a.stores.clear();
        assertThat(rebuild().isSuccessful()).isFalse();
        assertThat(a.stores).isEmpty();
        assertThat(b.stores).isEmpty();
    }

    @Test
    void legacyIntentCannotBeUsedAsProofOfOwnership() {
        var old = new DocIndexState("src");
        old.setContentHash("1");
        repo.save("src#generation", old);
        a.prepare("a-g1");
        assertThat(rebuild().isSuccessful()).isFalse();
        assertThat(repo.load("src#generation").get("src").getSchemaVersion()).isOne();
        assertThat(a.data(1)).isEmpty();
    }

    @Test
    void versionTwoBindingAloneDoesNotEstablishOwnership() {
        var old = new DocIndexState("src");
        old.setSchemaVersion(2);
        old.setContentHash("1");
        old.setBinding(new IndexGenerationBinding(false, Map.of(
                "a", new IndexGenerationBinding.Destination("a", null, "a-g1"),
                "b", new IndexGenerationBinding.Destination("b", null, "b-g1"))));
        repo.save("src#generation", old);
        b.prepare("b-g1");
        assertThat(rebuild().getManualInterventionHint()).contains("b-g1");
        assertThat(a.stores).isEmpty();
        b.stores.clear();
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(repo.load("src#generation").get("src").getSchemaVersion()).isEqualTo(4);
    }

    @Test
    void cleanupRetriesOnlyAfterAllPhysicalTargetsAreGone() {
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(rebuild().isSuccessful()).isTrue();
        repo.save("src", new DocIndexState("original"));
        repo.save("src2@g1", new DocIndexState("other"));
        b.failDrop = true;
        var partial = rebuild();
        assertThat(partial.isSuccessful()).isTrue();
        assertThat(partial.getManualInterventionHint()).contains("b-g1");
        assertThat(a.data(1)).isNull();
        assertThat(b.data(1)).isNotEmpty();
        assertThat(repo.load("src@g1")).containsKey("d");
        b.failDrop = false;
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(repo.load("src@g1")).isEmpty();
        assertThat(repo.load("src@g2")).isEmpty();
        for (int gen = 3; gen <= 5; gen++) assertThat(repo.load("src@g" + gen)).containsKey("d");
        assertThat(repo.load("src")).containsKey("original");
        assertThat(repo.load("src2@g1")).containsKey("other");
    }

    @Test
    void generationProbeRejectsLossOfOwnershipDataBeforeAnyCreation() {
        repo.stripCreated = true;
        assertThat(rebuild().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.stores).isEmpty();
        assertThat(b.stores).isEmpty();
        assertThat(repo.load("src#generation")).isEmpty();
    }

    @Test
    void interruptedConfirmationLeavesAnUnownedTargetUntilManuallyResolved() {
        repo.dropConfirmed = true;
        assertThat(rebuild().getManualInterventionHint()).contains("a-g1");
        assertThat(a.data(1)).isEmpty();
        assertThat(b.data(1)).isNull();
        repo.dropConfirmed = false;
        assertThat(rebuild().getManualInterventionHint()).contains("a-g1");
        assertThat(a.current).isNull();
    }

    @Test
    void creationRaceCannotAdoptAnIndexCreatedByAnotherWriter() {
        b.createConflict = true;
        assertThat(rebuild().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(b.data(1)).containsEntry("other", "external");
        assertThat(rebuild().getManualInterventionHint()).contains("b-g1");
        assertThat(a.current).isNull();
        assertThat(b.current).isNull();
    }

    @Test
    void stateCleanupFailureDoesNotUndoSwitchAndCanBeRetried() {
        assertThat(rebuild(1).isSuccessful()).isTrue();
        assertThat(rebuild(1).isSuccessful()).isTrue();
        repo.failCleanup = true;
        var report = rebuild(1);
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.getManualInterventionHint()).contains("src@g1");
        assertThat(a.current).isEqualTo("a-g3");
        assertThat(a.data(1)).isNull();
        assertThat(b.data(1)).isNull();
        assertThat(repo.load("src@g1")).isNotEmpty();
        repo.failCleanup = false;
        assertThat(rebuild(1).isSuccessful()).isTrue();
        assertThat(repo.load("src@g1")).isEmpty();
        assertThat(repo.load("src@g2")).isEmpty();
        assertThat(repo.load("src@g3")).isNotEmpty();
        assertThat(repo.load("src@g4")).isNotEmpty();
    }

    @Test
    void reservedPartitionUsedByAnotherSourceStopsCleanup() {
        assertThat(rebuild(0).isSuccessful()).isTrue();
        repo.save("src@g1#generation", new DocIndexState("src@g1"));
        var report = rebuild(0);
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.getManualInterventionHint()).contains("src@g1");
        assertThat(a.data(1)).isNotEmpty();
        assertThat(repo.load("src@g1")).isNotEmpty();
        repo.remove("src@g1#generation", "src@g1");
        assertThat(rebuild(0).isSuccessful()).isTrue();
        assertThat(repo.load("src@g1")).isEmpty();
        assertThat(repo.load("src@g2")).isEmpty();
    }

    @Test
    void eachRunReadsTheSourceOnlyOnceAndDoesNotRepeatSuccessfulWrites() {
        b.failIngest = true;
        assertThat(rebuild().getFailureStage()).isEqualTo(ReindexReport.STAGE_INDEX);
        assertThat(source.reads).isOne();
        assertThat(a.writes).isOne();
        b.failIngest = false;
        assertThat(rebuild().isSuccessful()).isTrue();
        assertThat(a.writes).isOne();
        assertThat(source.reads).isEqualTo(2);
        assertThat(increment().getFailed()).isZero();
        assertThat(source.reads).isEqualTo(3);
    }

    private ReindexReport rebuild() {
        return rebuild(2);
    }

    private ReindexReport rebuild(int keep) {
        return new ReindexPipeline(source, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                List.of(new MarkdownStructureParser()), null, keep, true, IndexTargetPolicy.legacy("src")).reindex();
    }

    private IndexRunReport increment() {
        return new IndexingPipeline(List.of(new MarkdownStructureParser()), null, List.of(a, b), repo,
                new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("src")).run(source);
    }

    static final class Source implements DocumentSource {
        int reads;
        String text = "first";
        public String name() { return "src"; }
        public List<SourceDocument> snapshot() {
            reads++;
            return text == null ? List.of() : List.of(new SourceDocument("d", text, "markdown"));
        }
    }

    static final class Repository extends InMemoryIndexStateRepository {
        int reads;
        public Map<String, DocIndexState> load(String partition) {
            reads++;
            return super.load(partition);
        }

        boolean dropSwitching;
        boolean failActivation;
        boolean loseAcknowledgement;
        boolean stripCreated;
        boolean stripHistory;
        boolean failRemovalCheckpoint;
        boolean dropConfirmed;
        boolean failCleanup;

        @Override
        public void removePartition(String partition) {
            if (failCleanup) throw new IllegalStateException("状态文件替换失败");
            super.removePartition(partition);
        }

        public void save(String partition, DocIndexState s) {
            if (stripHistory) s.setGenerationHistory(null);
            if (failRemovalCheckpoint && partition.equals("src#generation")
                    && s.getGenerationHistory().managed().values().stream().anyMatch(e -> !e.removed().isEmpty())) {
                throw new IllegalStateException("进度提交失败");
            }
            if (stripCreated && s.getSchemaVersion() >= 3) {
                s.setBinding(new IndexGenerationBinding(s.getBinding().switching(), s.getBinding().targets()));
            }
            if (dropConfirmed && partition.equals("src#generation") && !s.getBinding().created().isEmpty()) return;
            if (dropSwitching && partition.equals("src#generation") && s.getBinding().switching()) return;
            boolean activating = partition.equals("src#generation") && "0".equals(s.getContentHash());
            if (activating && failActivation) throw new IllegalStateException("save failed");
            super.save(partition, s);
            if (activating && loseAcknowledgement) throw new IllegalStateException("lost reply");
        }
    }

    static final class Store implements IndexSink, CollectionSwitcher, IndexTargetFactory {
        final Map<String, Map<String, String>> stores = new LinkedHashMap<>();
        final String name;
        String current;
        boolean throwAfterSwitch;
        boolean ignoreSwitch;
        boolean rejectRollback;
        int writes;
        boolean failCreation;
        boolean failIngest;
        boolean createConflict;
        boolean loseReply;
        boolean failDrop;
        String protectedName;
        int drops;

        Store(String name) { this.name = name; }
        public String name() { return name; }
        ReindexTarget target() { return new ReindexTarget(this, this, name); }
        Map<String, String> data(int generation) { return stores.get(name + "-g" + generation); }
        public void prepare(String physical) { stores.computeIfAbsent(physical, key -> new LinkedHashMap<>()); }
        public void createExclusive(String physical) {
            if (createConflict) {
                prepare(physical);
                stores.get(physical).put("other", "external");
            }
            if (failCreation || stores.putIfAbsent(physical, new LinkedHashMap<>()) != null) {
                throw new IllegalStateException("重名或创建失败");
            }
            if (loseReply) throw new IllegalStateException("创建回执丢失");
        }
        int checks;
        public boolean exists(String physical) { checks++; return stores.containsKey(physical); }
        public void drop(String physical) {
            drops++;
            if (physical.equals(protectedName)) throw new IllegalStateException("另有别名指向该目标");
            if (failDrop) throw new IllegalStateException("删除失败");
            stores.remove(physical);
        }
        public String resolveCurrent(String logical) { return current; }
        public void switchTo(String logical, String physical) {
            if (rejectRollback && physical.endsWith("-g1")) throw new IllegalStateException("rollback refused");
            if (ignoreSwitch) return;
            current = physical;
            if (throwAfterSwitch) {
                throwAfterSwitch = false;
                throw new IllegalStateException("lost switch reply");
            }
        }
        public void upsert(String id, List<DocumentChunk> chunks) { fail("禁止使用未绑定的写入端"); }
        public void delete(String id, List<String> ids) { fail("禁止使用未绑定的写入端"); }

        public IndexSink sinkFor(String physical) {
            return new IndexSink() {
                public String name() { return name; }
                public void upsert(String id, List<DocumentChunk> chunks) {
                    writes++;
                    if (failIngest) throw new IllegalStateException("写入失败");
                    chunks.forEach(chunk -> stores.get(physical).put(chunk.getId(), chunk.getContent()));
                }
                public void delete(String id, List<String> ids) {
                    ids.forEach(stores.get(physical)::remove);
                }
            };
        }
    }
}
