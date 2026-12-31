package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
import io.nebula.ai.core.model.Document;
import io.nebula.ai.core.model.Document;
import io.nebula.ai.spring.config.VectorStoreProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaApi.GetEmbeddingResponse;
import org.springframework.ai.chroma.vectorstore.ChromaApi.GetEmbeddingsRequest;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeChromaVectorStoreTest {

    private final ChromaApi api = mock(ChromaApi.class);
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final VectorStoreProperties properties = new VectorStoreProperties();
    private SpringAIVectorStoreService service;

    @BeforeEach
    void setup() throws Exception {
        when(api.getCollection("SpringAiTenant", "SpringAiDatabase", "books"))
                .thenReturn(new ChromaApi.Collection("collection-id", "books", Map.of()));
        var backend = new NativeChromaVectorStore(api, model, "books", false);
        backend.afterPropertiesSet();
        service = new SpringAIVectorStoreService(backend, mock(EmbeddingService.class), properties);
    }

    @Test
    void failedPreReadAndIdentityConflictCannotReachEmbeddingOrWrite() {
        when(api.getEmbeddings(any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("读取失败"))
                .thenReturn(new GetEmbeddingResponse(List.of("id"), null, List.of("old"),
                        List.of(Map.of("nebula_id", "other"))));
        assertThatThrownBy(() -> service.update(Document.simple("id", "new")))
                .isInstanceOf(VectorStoreException.class).hasRootCauseMessage("读取失败");
        assertThatThrownBy(() -> service.update(Document.simple("id", "new")))
                .isInstanceOf(VectorStoreException.class).hasRootCauseMessage("Chroma 旧文档身份不符: id");
        verifyNoInteractions(model);
        verify(api, never()).upsertEmbeddings(any(), any(), any(), any());
    }

    @Test
    void extraKeysRejectBothAcknowledgedAndUncertainUpdates() {
        var document = Document.simple("id", "new");
        var old = new GetEmbeddingResponse(List.of("id"), null, List.of("old"), List.of(Map.of("source", "old")));
        var stale = new GetEmbeddingResponse(List.of("id"), null, List.of("new"),
                List.of(Map.of("nebula_id", "id", "source", "old",
                        "nebula_created_at", document.getCreatedAt().toString(),
                        "nebula_updated_at", document.getUpdatedAt().toString())));
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(old, stale, old, stale);
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0}));
        doNothing().doThrow(new RuntimeException(new java.io.IOException("确认丢失")))
                .when(api).upsertEmbeddings(any(), any(), any(), any());
        assertThatThrownBy(() -> service.update(document)).isInstanceOf(VectorStoreException.class)
                .hasMessageContaining("元数据不符");
        assertThatThrownBy(() -> service.update(document)).isInstanceOf(VectorStoreException.class)
                .hasMessageContaining("结果未知").hasRootCauseMessage("确认丢失");
        verify(api, times(2)).upsertEmbeddings(any(), any(), any(), any());
        verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
    }

    @Test
    void explicitLimitBatchingAndBusinessOrder() {
        when(api.getEmbeddings(eq("SpringAiTenant"), eq("SpringAiDatabase"), eq("collection-id"), any()))
                .thenAnswer(call -> {
                    GetEmbeddingsRequest request = call.getArgument(3);
                    assertThat(request.ids()).doesNotHaveDuplicates().hasSizeLessThanOrEqualTo(128);
                    assertThat(request.limit()).isEqualTo(request.ids().size());
                    var matches = request.ids().reversed().stream().filter(id -> !id.equals("missing")).toList();
                    return new GetEmbeddingResponse(matches, null, matches,
                            matches.stream().map(id -> Map.of("nebula_id", id, "id", "ignored")).toList());
                });

        var ids = new ArrayList<>(IntStream.range(0, 999).mapToObj(String::valueOf).toList());
        ids.addAll(List.of("0", "missing", "1"));
        var result = service.getAll(ids);

        assertThat(result).extracting(Document::getId)
                .containsExactlyElementsOf(ids.stream().filter(id -> !"missing".equals(id)).toList());
        verify(api, times(8)).getEmbeddings(any(), any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test
    void laterBatchFailureIsNotReportedAsMissing() {
        when(api.getEmbeddings(any(), any(), any(), any()))
                .thenReturn(new GetEmbeddingResponse(List.of(), null, null, null))
                .thenThrow(new IllegalStateException("存储不可读"));
        assertThatThrownBy(() -> service.getAll(IntStream.range(0, 129).mapToObj(String::valueOf).toList()))
                .isInstanceOf(VectorStoreException.class).hasRootCauseMessage("存储不可读");
    }

    @Test
    void readsAllPagesBeforeDeletionAndChecksTheSameTypedFilter() {
        when(api.getEmbeddings(any(), any(), eq("collection-id"), any()))
                .thenReturn(ids("a", "b"), ids("c"), ids(), ids());
        when(api.deleteEmbeddings(any(), any(), eq("collection-id"), any())).thenReturn(200);
        assertThat(service.deleteByFilter(Map.of("category", "a'b", "active", false, "edition", 3)))
                .isEqualTo(3);

        var reads = ArgumentCaptor.forClass(GetEmbeddingsRequest.class);
        var deletes = ArgumentCaptor.forClass(ChromaApi.DeleteEmbeddingsRequest.class);
        var order = inOrder(api);
        // 每页之间还会核对集合 ID，按顺序消费前三页并单独断言读取总次数。
        verify(api, times(4)).getEmbeddings(any(), any(), eq("collection-id"), any());
        order.verify(api, calls(3)).getEmbeddings(any(), any(), eq("collection-id"), reads.capture());
        order.verify(api).deleteEmbeddings(any(), any(), eq("collection-id"), deletes.capture());
        order.verify(api).getEmbeddings(any(), any(), eq("collection-id"), reads.capture());
        var where = deletes.getValue().where();
        assertThat(new ArrayList<Object>((List<?>) where.get("$and"))).containsExactlyInAnyOrder(
                Map.of("category", Map.of("$eq", "a'b")),
                Map.of("active", Map.of("$eq", false)),
                Map.of("edition", Map.of("$eq", 3)));
        assertThat(reads.getAllValues()).extracting(GetEmbeddingsRequest::offset).containsExactly(0, 2, 3, 0);
        assertThat(reads.getAllValues()).allSatisfy(page -> {
            assertThat(page.include()).isEmpty();
            assertThat(page.where()).isEqualTo(where);
        });
        verifyNoInteractions(model);
    }

    @Test
    void countFailureOrRepeatedPageNeverStartsDeletion() {
        when(api.getEmbeddings(any(), any(), any(), any()))
                .thenReturn(ids("a")).thenThrow(new IllegalStateException("分页超时")).thenReturn(ids("a"));
        assertThatThrownBy(() -> service.deleteByFilter(Map.of("key", 1)))
                .isInstanceOf(VectorStoreException.class).hasRootCauseMessage("分页超时");
        assertThatThrownBy(() -> service.deleteByFilter(Map.of("key", 1)))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("分页异常");
        verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
    }

    @Test
    void dropAndRecreateDoesNotDeleteNewCollection() {
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(ids("a"), ids());
        when(api.getCollection(any(), any(), any())).thenReturn(new ChromaApi.Collection("new", "books", Map.of()));
        assertThatThrownBy(() -> service.deleteByFilter(Map.of("key", 1)))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("目标集合已切换");
        verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
    }

    @Test
    void rejectsNonSuccessAndPartialDeleteAndOnlyCountsRemainingOnRetry() {
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(
                ids("a", "b"), ids(), ids("a", "b"), ids(), ids("b"), ids(), ids("b"), ids(), ids());
        when(api.deleteEmbeddings(any(), any(), any(), any())).thenReturn(403, 200);
        Map<String, Object> filter = Map.of("active", true);
        assertThatThrownBy(() -> service.deleteByFilter(filter))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("403");
        assertThatThrownBy(() -> service.deleteByFilter(filter))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("剩余 1");
        assertThat(service.deleteByFilter(filter)).isOne();
        assertThat(service.deleteByFilter(filter)).isZero();
        verify(api, times(3)).deleteEmbeddings(any(), any(), any(), any());
    }

    @Test
    void absentAndUnavailableAreDistinctAndExplicitCreationNeverWrites() {
        clearInvocations(api);
        assertThatThrownBy(() -> service.createCollection(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createCollection(2)).hasMessageContaining("不支持");
        verifyNoInteractions(api, model);

        when(api.getCollection(any(), any(), any())).thenReturn(null)
                .thenThrow(new IllegalStateException("权限不足"))
                .thenReturn(new ChromaApi.Collection("new-id", "books", Map.of()));
        assertThat(service.collectionExists()).isFalse();
        assertThatThrownBy(service::collectionExists).hasRootCauseMessage("权限不足");
        assertThatThrownBy(service::collectionExists).hasMessageContaining("切换");
        verifyNoInteractions(model);
    }

    @Test
    void queryPreservesDistanceOrderAndPassesTypedFilter() {
        when(api.queryCollection(eq("SpringAiTenant"), eq("SpringAiDatabase"), eq("collection-id"), any()))
                .thenReturn(new ChromaApi.QueryResponse(List.of(List.of("z", "a")), null,
                        List.of(List.of("甲", "乙")), List.of(List.of(Map.of(), Map.of())), List.of(List.of(3d, 3d))));
        var vector = List.of(1d, -2d);
        var results = service.searchByVector(vector, 2, Map.of("revision", 7));
        assertThat(results.getDocumentIds()).containsExactly("z", "a");
        assertThat(results.getTotalFound()).isEqualTo(2);
        assertThat(results.getMinScore()).isEqualTo(-2d);
        service.searchByVector(vector, 2);

        var requests = ArgumentCaptor.forClass(ChromaApi.QueryRequest.class);
        verify(api, times(2)).queryCollection(any(), any(), any(), requests.capture());
        var request = requests.getAllValues().getFirst();
        assertThat(request.queryEmbeddings().getFirst()).containsExactly(1f, -2f);
        assertThat(request.nResults()).isEqualTo(2);
        assertThat(request.where()).isEqualTo(Map.of("revision", Map.of("$eq", 7)));
        assertThat(requests.getValue().where()).isNull();
        verifyNoInteractions(model);
    }

    @Test
    void countIsReadOnlyAndAbortsOnTargetChangeOrRepeatedPage() {
        when(api.countEmbeddings(any(), any(), eq("collection-id"))).thenReturn(2147483648L);
        assertThat(service.count()).isEqualTo(2147483648L);
        assertThat(service.count(Map.of())).isEqualTo(2147483648L);
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(ids("a"));
        assertThatThrownBy(() -> service.count(Map.of("tag", 1))).hasMessageContaining("分页异常");
        when(api.getCollection(any(), any(), any())).thenReturn(new ChromaApi.Collection("collection-id", "books", Map.of()))
                .thenReturn(new ChromaApi.Collection("replaced", "books", Map.of()));
        assertThatThrownBy(() -> service.count(Map.of("tag", 1))).hasMessageContaining("切换");
        verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test
    void clearReportsConfirmedAndUncertainProgressAndRetriesOnlyRemainder() {
        properties.setClearCollection("books");
        when(api.countEmbeddings(any(), any(), any())).thenReturn(3L, 1L, 1L, 0L);
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(ids("a", "b"), ids("c"), ids("c"));
        when(api.deleteEmbeddings(any(), any(), any(), any())).thenReturn(200, 503, 200);
        assertThatThrownBy(service::clear).hasMessageContaining("已确认删除 2")
                .hasMessageContaining("未确认批次 1").hasMessageContaining("503");
        assertThat(service.clear()).isTrue();
        var pages = ArgumentCaptor.forClass(GetEmbeddingsRequest.class);
        verify(api, times(3)).getEmbeddings(any(), any(), eq("collection-id"), pages.capture());
        assertThat(pages.getAllValues()).allSatisfy(page -> {
            assertThat(page.offset()).isZero();
            assertThat(page.limit()).isEqualTo(512);
            assertThat(page.include()).isEmpty();
        });
        var batches = ArgumentCaptor.forClass(ChromaApi.DeleteEmbeddingsRequest.class);
        verify(api, times(3)).deleteEmbeddings(any(), any(), eq("collection-id"), batches.capture());
        assertThat(batches.getAllValues()).extracting(ChromaApi.DeleteEmbeddingsRequest::ids)
                .containsExactly(List.of("a", "b"), List.of("c"), List.of("c"));
        verify(api, never()).deleteCollection(any(), any(), any());
        verifyNoInteractions(model);
    }

    @Test
    void clearStopsOnNoProgressOrChangedCollectionBeforeDelete() {
        properties.setClearCollection("books");
        when(api.countEmbeddings(any(), any(), any())).thenReturn(1L);
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(ids("a"));
        when(api.deleteEmbeddings(any(), any(), any(), any())).thenReturn(200);
        assertThatThrownBy(service::clear).hasMessageContaining("清空数量不符");
        var current = new ChromaApi.Collection("collection-id", "books", Map.of());
        when(api.getCollection(any(), any(), any())).thenReturn(current, current,
                new ChromaApi.Collection("new-id", "books", Map.of()));
        assertThatThrownBy(service::clear).hasMessageContaining("切换");
        verify(api, times(1)).deleteEmbeddings(any(), any(), any(), any());
        verifyNoInteractions(model);
    }

    private GetEmbeddingResponse ids(String... ids) {
        return new GetEmbeddingResponse(List.of(ids), null, null, null);
    }

    @Test
    void missingMalformedAndStaleEmbeddingsCannotConfirmAReplacement() {
        var document = Document.simple("id", "new");
        var metadata = Map.of("nebula_id", "id", "nebula_created_at", document.getCreatedAt().toString(),
                "nebula_updated_at", document.getUpdatedAt().toString());
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0}));
        for (List<float[]> vectors : java.util.Arrays.<List<float[]>>asList(null, List.of(),
                List.of(new float[]{1, 0}, new float[]{1, 0}), List.of(new float[]{1}),
                List.of(new float[]{Float.NaN, 0}), List.of(new float[]{Float.POSITIVE_INFINITY, 0}),
                List.of(new float[]{Math.nextDown(1f), 0}))) {
            var invalid = new GetEmbeddingResponse(List.of("id"), vectors, List.of("new"), List.of(metadata));
            when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(ids(), invalid);
            assertThatThrownBy(() -> service.update(document)).isInstanceOf(VectorStoreException.class)
                    .hasMessageContaining("向量");
        }
    }


    @Test
    void cosineToleratesAtMostTwoFloatStepsOnlyAfterAcknowledgement() {
        when(api.getCollection(any(), any(), any())).thenReturn(
                new ChromaApi.Collection("collection-id", "books", Map.of("hnsw:space", "cosine")));
        var doc = Document.simple("id", "new");
        var metadata = Map.of("nebula_id", "id", "nebula_created_at", doc.getCreatedAt().toString(),
                "nebula_updated_at", doc.getUpdatedAt().toString());
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, -1}));
        float low = Math.nextDown(Math.nextDown(1f));
        var rounded = new GetEmbeddingResponse(List.of("id"), List.of(new float[]{low, -low}),
                List.of("new"), List.of(metadata));
        var wrong = new GetEmbeddingResponse(List.of("id"), List.of(new float[]{Math.nextDown(low), -1}),
                List.of("new"), List.of(metadata));
        when(api.getEmbeddings(any(), any(), any(), any())).thenReturn(ids(), rounded, ids(), wrong, ids(), rounded);
        doNothing().doNothing().doThrow(new RuntimeException(new java.io.IOException("确认丢失")))
                .when(api).upsertEmbeddings(any(), any(), any(), any());
        assertThat(service.update(doc)).isTrue();
        assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class);
        assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class)
                .hasMessageContaining("结果未知").hasRootCauseMessage("确认丢失");
    }
}
