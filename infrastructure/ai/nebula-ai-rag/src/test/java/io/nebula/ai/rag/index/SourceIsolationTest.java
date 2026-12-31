package io.nebula.ai.rag.index;

import io.nebula.ai.core.model.Document;
import io.nebula.ai.core.model.SearchRequest;
import io.nebula.ai.core.model.SearchResult;
import io.nebula.ai.core.vectorstore.VectorStoreService;
import io.nebula.ai.rag.chunking.pack.PackOptions;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import io.nebula.ai.rag.fusion.RrfFusionStrategy;
import io.nebula.ai.rag.pipeline.ContextAssembler;
import io.nebula.ai.rag.retriever.RagSearchDocument;
import io.nebula.ai.rag.retriever.RetrievalResult;
import io.nebula.ai.rag.retriever.SearchServiceRetriever;
import io.nebula.ai.rag.retriever.VectorStoreRetriever;
import io.nebula.search.core.SearchService;
import io.nebula.search.core.model.DocumentResult;
import io.nebula.search.core.model.SearchDocument;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SourceIsolationTest {
    private final InMemoryIndexStateRepository repo = new InMemoryIndexStateRepository();
    private final IndexRecoveryTest.Backend a = new IndexRecoveryTest.Backend("a");
    private final IndexRecoveryTest.Backend b = new IndexRecoveryTest.Backend("b");

    record Source(String name, List<SourceDocument> snapshot) implements DocumentSource {}

    private Source doc(String source, String id, String content) {
        return new Source(source, List.of(new SourceDocument(id, content, "markdown")));
    }

    private IndexingPipeline pipeline(IndexStateRepository repository, IndexTargetPolicy policy) {
        var options = PackOptions.defaults();
        options.setMaxChunkSize(48);
        options.setOverlap(0);
        return new IndexingPipeline(List.of(new MarkdownStructureParser()), options, List.of(a, b),
                repository, new IndexPlanner(), List.of(), policy);
    }

    @Test
    void twoSourcesCanShrinkResumeAndDeleteAcrossRestarts() {
        var shared = IndexTargetPolicy.shared();
        var x = doc("X#中", "d", "old ".repeat(60));
        var y = doc("Y", "d", "keep");
        assertThat(pipeline(repo, shared).run(x).getAdded()).isOne();
        assertThat(a.data.size()).isGreaterThan(1);
        assertThat(pipeline(repo, shared).run(y).getAdded()).isOne();
        String yId = repo.load("Y").get("d").getChunkIds().getFirst();
        b.failWrite = true;
        var shorter = doc(x.name(), "d", "new");
        assertThat(pipeline(repo, shared).run(shorter).getFailed()).isOne();
        var pending = repo.load(x.name()).get("d");
        assertThat(pending.getChunkIdFormat()).isEqualTo("source-v2");
        assertThat(pending.getProgress()).isNotNull();
        b.failWrite = false;
        assertThat(pipeline(repo, shared).run(shorter).getUpdated()).isOne();
        assertThat(a.data).hasSize(2).isEqualTo(b.data);
        assertThat(pipeline(repo, shared).run(new Source(x.name(), List.of())).getDeleted()).isOne();
        assertThat(pipeline(repo, shared).run(y).getUpdated()).isZero();
        assertThat(a.data).isEqualTo(Map.of(yId, "keep")).isEqualTo(b.data);
        assertThat(repo.load(x.name())).isEmpty();
    }

    @Test
    void searchVectorFusionAndCitationsUseTheSameSourceScopedId() {
        var search = mock(SearchService.class);
        var vector = mock(VectorStoreService.class);
        var documents = new ArrayList<Document>();
        var hits = new ArrayList<SearchDocument<RagSearchDocument>>();
        when(vector.upsert(any(Document.class))).thenAnswer(call -> documents.add(call.getArgument(0)));
        when(search.indexExists("docs")).thenReturn(true);
        when(search.indexDocument(eq("docs"), anyString(), any(RagSearchDocument.class))).thenAnswer(call -> {
            hits.add(new SearchDocument<>(call.getArgument(1), call.getArgument(2)));
            var result = new DocumentResult();
            result.setSuccess(true);
            return result;
        });
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null,
                List.of(new SearchServiceIndexSink(search, "docs", null, null), new VectorStoreIndexSink(vector)),
                repo, new IndexPlanner());
        for (Source input : List.of(doc("中#A", "d", "1"), doc("中", "A#d", "2"), doc("中#a", "d", "3"))) {
            assertThat(pipeline.run(input).getAdded()).isOne();
        }
        assertThat(documents).hasSize(3);
        assertThat(hits).hasSize(3);
        for (int i = 0; i < hits.size(); i++) {
            var doc = documents.get(i);
            var hit = hits.get(i);
            assertThat(doc.getId()).isEqualTo(hit.getId()).isEqualTo(hit.getSource().getId());
            assertThat(doc.getMetadata()).containsEntry("docId", hit.getSource().getDocId())
                    .containsEntry("sourceName", hit.getSource().getMetadata().get("sourceName"));
        }
        when(vector.search(any(SearchRequest.class))).thenReturn(SearchResult.simple(documents.stream()
                .map(doc -> SearchResult.DocumentResult.fromDocument(doc, 1)).toList()));
        var found = new io.nebula.search.core.model.SearchResult<RagSearchDocument>();
        found.setDocuments(hits);
        found.setTotalHits(3);
        when(search.search(any(), eq(RagSearchDocument.class))).thenReturn(found);
        var keyword = new SearchServiceRetriever(search, "docs", 1).retrieve("test", 5, Map.of());
        var semantic = new VectorStoreRetriever(vector, 1, 0).retrieve("test", 5, Map.of());
        assertThat(keyword).hasSize(3);
        assertThat(semantic).hasSize(3);
        var fused = new RrfFusionStrategy().fuse(List.of(keyword, semantic), List.of(1d, 1d), 5);
        var citations = new ContextAssembler(500, "[%d]%s").assembleDetailed(fused).getCitationMap();
        assertThat(citations.values()).extracting(RetrievalResult::getId)
                .containsExactlyElementsOf(documents.stream().map(Document::getId).toList());
        assertThat(citations.values()).extracting(item -> item.getMetadata().get("sourceName"))
                .containsExactly("中#A", "中", "中#a");
    }

    @Test
    void legacyMissingManifestCannotBeReplacedOrDeletedButOtherDocumentsProceed() {
        var old = new DocIndexState("d");
        old.setSinkStatus(Map.of("a", SinkStatus.DONE, "b", SinkStatus.PENDING));
        repo.save("X", old);
        a.data.putAll(Map.of("d#0", "old", "d#1", "tail"));
        var snapshot = new Source("X", List.of(new SourceDocument("d", "new", "markdown"),
                new SourceDocument("other", "ok", "markdown")));
        assertThat(pipeline(repo, IndexTargetPolicy.shared()).run(snapshot).getFailed()).isOne();
        assertThat(a.writes).isZero();
        var legacy = pipeline(repo, IndexTargetPolicy.legacy("X"));
        var report = legacy.run(snapshot);
        assertThat(report.getFailed()).isOne();
        assertThat(report.getAdded()).isOne();
        assertThat(report.toComparableSummary()).contains("X", "d@", "后端", "清单");
        assertThat(legacy.run(new Source("X", List.of())).getFailed()).isOne();
        assertThat(repo.load("X").get("d").getChunkIds()).isNull();
        assertThat(a.data).isEqualTo(Map.of("d#0", "old", "d#1", "tail"));
        old.setChunkIds(List.of("d#0", "d#1"));
        repo.save("X", old);
        assertThat(legacy.run(doc("X", "d", "new")).getUpdated()).isOne();
        assertThat(a.data).isEqualTo(Map.of("d#0", "new")).isEqualTo(b.data);
        assertThat(repo.load("X").get("d").getChunkIdFormat()).isEqualTo("legacy");
        assertThat(legacy.run(new Source("X", List.of())).getDeleted()).isOne();
        assertThat(a.data).isEmpty();
        assertThat(b.data).isEmpty();
    }

    @Test
    void completeZeroChunksAndUnknownChunksAreDifferent() {
        var old = new DocIndexState("d");
        old.setSinkStatus(Map.of("a", SinkStatus.DONE));
        old.setContentHash("hash");
        repo.save("X", old);
        var pipeline = pipeline(repo, IndexTargetPolicy.legacy("X"));
        assertThat(pipeline.run(new Source("X", List.of())).getFailed()).isOne();
        old.setChunkIds(List.of());
        repo.save("X", old);
        assertThat(pipeline.run(new Source("X", List.of())).getDeleted()).isOne();
    }

    @Test
    void formatLossAndOwnershipMismatchBlockMutation() {
        var source = doc("X", "d", "body");
        assertThatThrownBy(() -> new IndexTargetPolicy(null, "legacy")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pipeline(repo, IndexTargetPolicy.legacy("Y")).run(source))
                .isInstanceOf(IllegalStateException.class);
        var lossy = new InMemoryIndexStateRepository() {
            @Override public void save(String name, DocIndexState state) {
                state.setChunkIdFormat(null);
                super.save(name, state);
            }
        };
        assertThatThrownBy(() -> pipeline(lossy, IndexTargetPolicy.shared()).run(source))
                .isInstanceOf(IllegalStateException.class);
        assertThat(a.writes).isZero();
        var store = new ActiveGenerationTest.Store("a");
        var shared = new ReindexPipeline(source, List.of(store.target()), repo, new IndexPlanner(),
                List.of(new MarkdownStructureParser()), null, 2);
        assertThat(shared.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(store.stores).isEmpty();
        var exclusive = new ReindexPipeline(source, List.of(store.target()), repo, new IndexPlanner(),
                List.of(new MarkdownStructureParser()), null, 2, true, new IndexTargetPolicy("X", "source-v2"));
        assertThat(exclusive.reindex().isSuccessful()).isTrue();
        var generation = repo.load("X#generation").get("X");
        assertThat(generation.getChunkIdFormat()).isEqualTo("source-v2");
        generation.setChunkIdFormat(null);
        repo.save("X#generation", generation);
        assertThat(exclusive.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(store.data(2)).isNull();
        assertThat(store.current).isEqualTo("a-g1");
    }
}
