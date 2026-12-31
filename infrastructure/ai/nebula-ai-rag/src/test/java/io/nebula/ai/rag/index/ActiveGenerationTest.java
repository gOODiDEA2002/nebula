package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ActiveGenerationTest {
    final Source source = new Source();
    final Repository repo = new Repository();
    final Store a = new Store("a");
    final Store b = new Store("b");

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
                List.of(a, b), repo, new IndexPlanner(), List.of(a.target(), b.target()));
        b.current = "wrong";
        assertThatThrownBy(() -> pipeline.run(source)).hasMessageContaining("wrong");
        assertThat(repo.load("src#generation").get("src").getBinding()).isNull();
        b.current = "b-g1";
        assertThat(pipeline.run(source).getDeleted()).isOne();
        assertThat(repo.load("src#generation").get("src").getBinding().targets()).containsOnlyKeys("a", "b");
        assertThat(a.data(1)).isEmpty();
        assertThat(b.data(1)).isEmpty();
    }

    private ReindexReport rebuild() {
        return new ReindexPipeline(source, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                List.of(new MarkdownStructureParser()), null, 2).reindex();
    }

    private IndexRunReport increment() {
        return new IndexingPipeline(List.of(new MarkdownStructureParser()), null, List.of(a, b), repo,
                new IndexPlanner()).run(source);
    }

    static final class Source implements DocumentSource {
        String text = "first";
        public String name() { return "src"; }
        public List<SourceDocument> snapshot() {
            return text == null ? List.of() : List.of(new SourceDocument("d", text, "markdown"));
        }
    }

    static final class Repository extends InMemoryIndexStateRepository {
        boolean dropSwitching;
        boolean failActivation;
        boolean loseAcknowledgement;

        public void save(String partition, DocIndexState s) {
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
        Store(String name) { this.name = name; }
        public String name() { return name; }
        ReindexTarget target() { return new ReindexTarget(this, this, name); }
        Map<String, String> data(int generation) { return stores.get(name + "-g" + generation); }
        public void prepare(String physical) { stores.computeIfAbsent(physical, key -> new LinkedHashMap<>()); }
        public boolean exists(String physical) { return stores.containsKey(physical); }
        public void drop(String physical) { stores.remove(physical); }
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
                    chunks.forEach(chunk -> stores.get(physical).put(chunk.getId(), chunk.getContent()));
                }
                public void delete(String id, List<String> ids) {
                    ids.forEach(stores.get(physical)::remove);
                }
            };
        }
    }
}
