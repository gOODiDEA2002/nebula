package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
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
    private SpringAIVectorStoreService service;

    @BeforeEach
    void setup() throws Exception {
        when(api.getCollection("SpringAiTenant", "SpringAiDatabase", "books"))
                .thenReturn(new ChromaApi.Collection("collection-id", "books", Map.of()));
        var backend = new NativeChromaVectorStore(api, model, "books", false);
        backend.afterPropertiesSet();
        service = new SpringAIVectorStoreService(backend, mock(EmbeddingService.class), new VectorStoreProperties());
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
        order.verify(api, times(3)).getEmbeddings(any(), any(), eq("collection-id"), reads.capture());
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

    private GetEmbeddingResponse ids(String... ids) {
        return new GetEmbeddingResponse(List.of(ids), null, null, null);
    }
}
