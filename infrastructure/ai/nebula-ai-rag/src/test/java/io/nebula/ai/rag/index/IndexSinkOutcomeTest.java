package io.nebula.ai.rag.index;

import io.nebula.ai.core.vectorstore.VectorStoreService;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import io.nebula.search.core.SearchService;
import io.nebula.search.core.model.BulkResult;
import io.nebula.search.core.model.IndexResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class IndexSinkOutcomeTest {
    private static final List<String> IDS = List.of("d#0", "d#1");
    private final SearchService search = mock(SearchService.class);
    private final SearchServiceIndexSink sink = new SearchServiceIndexSink(search, "docs", null, null);
    private final InMemoryIndexStateRepository repo = new InMemoryIndexStateRepository();
    private final DocumentSource empty = new DocumentSource() {
        public String name() { return "src"; }
        public List<SourceDocument> snapshot() { return List.of(); }
    };

    @Test
    void onlyConfirmedDeletionCanRemoveProgress() {
        var pipeline = new IndexingPipeline(List.of(new MarkdownStructureParser()), null,
                List.of(sink), repo, new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("src"));
        var state = new DocIndexState("d");
        state.setChunkIds(IDS);
        state.setSinkStatus(Map.of(sink.name(), SinkStatus.DONE));
        repo.save("src", state);
        when(search.indexExists("docs")).thenThrow(new IllegalStateException("timeout")).thenReturn(true);
        BulkResult contradictory = result(true, 2, 2, 0);
        contradictory.setErrors(List.of("failure"));
        contradictory.setSuccessfulIds(IDS);
        BulkResult mismatched = result(true, 2, 2, 0);
        mismatched.setSuccessfulIds(List.of("d#0", "other"));
        when(search.bulkDeleteDocuments("docs", IDS))
                .thenReturn(null, result(false, 2, 2, 0), result(true, 2, 1, 1),
                        result(true, 1, 1, 0), result(true, 2, 1, 0), contradictory, mismatched, result(true, 2, 2, 0));
        for (int i = 0; i < 8; i++) {
            IndexRunReport report = pipeline.run(empty);
            assertThat(report.getDeleted()).as("attempt %d", i).isZero();
            assertThat(report.getFailed()).isOne();
            assertThat(repo.load("src")).containsKey("d");
        }
        assertThat(pipeline.run(empty).getDeleted()).isOne();
        assertThat(repo.load("src")).isEmpty();
        assertThat(pipeline.run(empty).getDeleted()).isZero();
        verify(search, times(8)).bulkDeleteDocuments("docs", IDS);
    }

    @Test
    void partialReceiptNarrowsDeletionOnlyWhenCountsAndIdsAgree() {
        when(search.indexExists("docs")).thenReturn(true);
        var partial = result(true, 2, 1, 1);
        partial.setSuccessfulIds(List.of("d#0"));
        var invalid = result(true, 2, 1, 1);
        invalid.setSuccessfulIds(IDS);
        when(search.bulkDeleteDocuments("docs", IDS)).thenReturn(partial, invalid);
        assertThatThrownBy(() -> sink.delete("d", IDS)).isInstanceOfSatisfying(IndexSinkException.class,
                failure -> assertThat(failure.getSucceededIds()).containsExactly("d#0"));
        assertThatThrownBy(() -> sink.delete("d", IDS)).isInstanceOfSatisfying(IndexSinkException.class,
                failure -> assertThat(failure.getSucceededIds()).isEmpty());
    }

    @Test
    void aShortVectorDeleteIsNotAnAcknowledgement() {
        VectorStoreService vector = mock(VectorStoreService.class);
        when(vector.deleteAll(IDS)).thenReturn(1, 2);
        var target = new VectorStoreIndexSink(vector);
        assertThatThrownBy(() -> target.delete("d", IDS)).isInstanceOf(IndexSinkException.class);
        target.delete("d", IDS);
    }

    @Test
    void missingIndexIsIdempotentAndCreationErrorsStopWrites() {
        sink.delete("d", IDS);
        verify(search, never()).bulkDeleteDocuments(any(), any());
        when(search.createIndex(eq("docs"), any())).thenReturn(IndexResult.error("docs", "denied"));
        var chunk = new io.nebula.ai.rag.chunking.DocumentChunk();
        chunk.setId("d#0");
        assertThatThrownBy(() -> sink.upsert("d", List.of(chunk)))
                .isInstanceOf(IndexSinkException.class).hasMessageContaining("denied");
        verify(search, never()).indexDocument(any(), any(), any());
    }

    static BulkResult result(boolean success, int total, int count, int failed) {
        BulkResult result = new BulkResult();
        result.setSuccess(success);
        result.setTotalCount(total);
        result.setSuccessCount(count);
        result.setFailureCount(failed);
        return result;
    }
}
