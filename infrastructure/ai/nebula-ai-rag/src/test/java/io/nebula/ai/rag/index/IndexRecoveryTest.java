package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.rag.chunking.pack.PackOptions;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class IndexRecoveryTest {
    private final Backend a = new Backend("a");
    private final Backend b = new Backend("b");
    private final Source source = new Source();
    private final State repo = new State();

    @Test
    void sourceRemovedAfterPartialWriteAndLostResponseCleansEverySink() {
        b.failWrite = true;
        assertThat(run().getFailed()).isOne();
        assertThat(a.data).isNotEmpty();
        assertThat(b.data).isNotEmpty();
        source.text = null;
        assertThat(run().getDeleted()).isOne();
        assertThat(a.data).isEmpty();
        assertThat(b.data).isEmpty();
        assertThat(repo.load("docs")).isEmpty();
    }

    @Test
    void retrySkipsOnlyBackendsConfirmedForTheSameVersion() {
        b.failWrite = true;
        assertThat(run().getFailed()).isOne();
        b.failWrite = false;
        assertThat(run().getUpdated()).isOne();
        assertThat(a.writes).isOne();
        assertThat(b.writes).isEqualTo(2);
        assertThat(repo.load("docs").get("d").getSchemaVersion()).isEqualTo(2);
        assertThat(run().getUpdated()).isZero();
        assertThat(b.writes).isEqualTo(2);
    }

    @Test
    void revertingToCommittedHashStillRepairsBothBackendsAndRemovesLongerVersion() {
        assertThat(run().getAdded()).isOne();
        Map<String, String> original = Map.copyOf(a.data);
        source.text = "long ".repeat(80);
        b.failWrite = true;
        assertThat(run().getFailed()).isOne();
        assertThat(a.data.size()).isGreaterThan(original.size());
        source.text = "short";
        b.failWrite = false;
        assertThat(run().getUpdated()).isOne();
        assertThat(a.data).isEqualTo(original);
        assertThat(b.data).isEqualTo(original);
    }

    @Test
    void deletedThenReappearingSourceCannotSkipFirstBackend() {
        run();
        source.text = null;
        b.failDelete = true;
        assertThat(run().getFailed()).isOne();
        assertThat(a.data).isEmpty();
        b.failDelete = false;
        source.text = "short";
        assertThat(run().getUpdated()).isOne();
        assertThat(a.data).isNotEmpty().isEqualTo(b.data);
    }

    @Test
    void savingIntentMustSucceedBeforeMutationAndLostProgressCanBeRetried() {
        repo.failOn = 1;
        assertThat(run().getFailed()).isOne();
        assertThat(a.data).isEmpty();
        repo.failOn = repo.saves + 2;
        assertThat(run().getFailed()).isOne();
        assertThat(a.data).isNotEmpty();
        source.text = null;
        assertThat(run().getDeleted()).isOne();
        assertThat(a.data).isEmpty();
    }

    @Test
    void missingOrDuplicateBackendNeverDiscardsProgress() {
        run();
        source.text = null;
        assertThat(pipeline(List.of(a)).run(source).getFailed()).isOne();
        assertThat(repo.load("docs")).containsKey("d");
        assertThatThrownBy(() -> pipeline(List.of(a, a))).isInstanceOf(IllegalArgumentException.class);
        assertThat(run().getDeleted()).isOne();
    }

    @Test
    void aRepositoryDroppingNewFieldsStopsBeforeAnyRemoteCall() {
        repo.dropProgress = true;
        assertThatThrownBy(this::run).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("IndexStateRepository");
        assertThat(a.writes).isZero();
        assertThat(b.writes).isZero();
        assertThat(repo.load("docs")).isEmpty();
    }

    @Test
    void versionOneDeletionUsesOriginalIdsAndKeepsUnknownOrphansForReview() {
        var known = new DocIndexState("d");
        known.setChunkIds(List.of("d#0"));
        known.setContentHash("old");
        known.setSinkStatus(Map.of("a", SinkStatus.DONE, "b", SinkStatus.DONE));
        repo.save("docs", known);
        var orphan = new DocIndexState("orphan");
        orphan.setSinkStatus(Map.of("a", SinkStatus.DONE));
        repo.save("docs", orphan);
        a.data.put("d#0", "old");
        b.data.put("d#0", "old");
        source.text = null;
        IndexRunReport report = run();
        assertThat(report.getDeleted()).isOne();
        assertThat(report.getFailed()).isOne();
        assertThat(a.data).isEmpty();
        assertThat(b.data).isEmpty();
        assertThat(repo.load("docs")).containsOnlyKeys("orphan");
    }

    @Test
    void afterPartialDeleteOnlyUnconfirmedIdsAreRetried() {
        source.text = "long ".repeat(40);
        run();
        source.text = null;
        a.partialDelete = true;
        assertThat(run().getFailed()).isOne();
        String confirmed = a.lastDelete.getFirst();
        a.partialDelete = false;
        assertThat(run().getDeleted()).isOne();
        assertThat(a.lastDelete).isNotEmpty().doesNotContain(confirmed);
        assertThat(a.data).isEmpty();
        assertThat(b.data).isEmpty();
    }

    @Test
    void cannotForgetADeletionThatFailedToRemoveTheDocumentState() {
        assertThat(run().getAdded()).isOne();
        source.text = null;
        repo.failRemove = true;
        assertThat(run().getFailed()).isOne();
        assertThat(repo.load("docs").get("d").getProgress()).isNotNull();
        repo.failRemove = false;
        assertThat(run().getDeleted()).isOne();
        assertThat(run().getDeleted()).isZero();
        assertThat(repo.load("docs")).isEmpty();
    }

    @Test
    void aMissingBackendProgressRecordCannotBecomeAnEmptyDeletion() {
        b.failWrite = true;
        assertThat(run().getFailed()).isOne();
        var saved = repo.load("docs").get("d");
        var progress = saved.getProgress();
        saved.setProgress(new IndexProgress(progress.targetVersion(), Map.of("a", progress.backends().get("a"))));
        repo.save("docs", saved);
        source.text = null;
        var report = run();
        assertThat(report.getFailed()).isOne();
        assertThat(report.getDeleted()).isZero();
        assertThat(repo.load("docs")).containsKey("d");
        assertThat(a.data).isNotEmpty();
        assertThat(b.data).isNotEmpty();
    }

    private IndexRunReport run() { return pipeline(List.of(a, b)).run(source); }

    private IndexingPipeline pipeline(List<IndexSink> sinks) {
        var options = PackOptions.defaults();
        options.setMaxChunkSize(48);
        options.setOverlap(0);
        return new IndexingPipeline(List.of(new MarkdownStructureParser()), options, sinks, repo, new IndexPlanner(), List.of(),
                IndexTargetPolicy.legacy("docs"));
    }

    static final class State extends InMemoryIndexStateRepository {
        int saves;
        int failOn;
        boolean dropProgress;
        boolean failRemove;

        @Override
        public void remove(String partition, String id) {
            if ("docs".equals(partition) && failRemove) throw new IllegalStateException("remove failed");
            super.remove(partition, id);
        }

        @Override
        public void save(String partition, DocIndexState state) {
            if ("docs".equals(partition) && ++saves == failOn) throw new IllegalStateException("disk full");
            if (dropProgress) state.setProgress(null);
            super.save(partition, state);
        }
    }

    static final class Source implements DocumentSource {
        String text = "short";
        public String name() { return "docs"; }
        public List<SourceDocument> snapshot() {
            return text == null ? List.of() : List.of(new SourceDocument("d", text, "markdown"));
        }
    }

    static final class Backend implements IndexSink {
        final Map<String, String> data = new LinkedHashMap<>();
        final String name;
        boolean failWrite;
        boolean failDelete;
        boolean partialDelete;
        List<String> lastDelete;
        int writes;

        Backend(String name) { this.name = name; }
        public String name() { return name; }

        public void upsert(String id, List<DocumentChunk> chunks) {
            writes++;
            for (var c : chunks) {
                data.put(c.getId(), c.getContent());
                if (failWrite) throw new IllegalStateException("lost response");
            }
        }

        public void delete(String id, List<String> ids) {
            if (failDelete) throw new IllegalStateException("interrupted deletion");
            lastDelete = List.copyOf(ids);
            if (partialDelete) {
                data.remove(ids.getFirst());
                throw new IndexSinkException(name, id, List.of(ids.getFirst()), "interrupted", null);
            }
            ids.forEach(data::remove);
        }
    }
}
