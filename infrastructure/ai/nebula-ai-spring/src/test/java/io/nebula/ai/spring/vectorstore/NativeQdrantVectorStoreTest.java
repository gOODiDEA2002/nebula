package io.nebula.ai.spring.vectorstore;

import com.google.common.util.concurrent.Futures;
import io.grpc.Status;
import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
import io.nebula.ai.spring.config.VectorStoreProperties;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.grpc.Collections.*;
import io.qdrant.client.grpc.Common;
import io.qdrant.client.grpc.Points;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.google.common.util.concurrent.Futures.immediateFuture;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeQdrantVectorStoreTest {

    private final QdrantClient client = mock(QdrantClient.class);
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final VectorStoreProperties properties = new VectorStoreProperties();
    private final List<Double> query = List.of(1d, 0d);
    private final SpringAIVectorStoreService service = service("books", true);

    private SpringAIVectorStoreService service(String collection, boolean mapping) {
        var store = QdrantVectorStoreFactory.create(client, model, collection, false,
                mapping, "test", "source_id");
        return new SpringAIVectorStoreService(store, mock(EmbeddingService.class), properties);
    }

    private static AliasDescription alias(String target) {
        return AliasDescription.newBuilder().setAliasName("books").setCollectionName(target).build();
    }

    private static CollectionInfo schema(Distance distance) {
        var vector = VectorParams.newBuilder().setDistance(distance).setSize(2);
        var params = CollectionParams.newBuilder().setVectorsConfig(VectorsConfig.newBuilder().setParams(vector));
        return CollectionInfo.newBuilder().setConfig(CollectionConfig.newBuilder().setParams(params)).build();
    }

    @Test
    void unsupportedInputNeverReachesBackend() {
        for (var vector : List.of(List.<Double>of(), List.of(Double.MAX_VALUE), List.of(Double.NaN),
                List.of(Double.NEGATIVE_INFINITY), Arrays.asList(0d, null))) {
            assertThatThrownBy(() -> service.searchByVector(vector, 1)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> service.searchByVector(null, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.searchByVector(query, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.searchByVector(query, 2, Map.of("a.b", 3)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.count(Map.of("a", List.of(1)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createCollection(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(service::clear).isInstanceOf(VectorStoreException.class);
        properties.setClearCollection("other");
        assertThatThrownBy(service::clear).isInstanceOf(VectorStoreException.class);
        properties.setClearCollection("books*");
        assertThatThrownBy(service("books*", false)::clear).isInstanceOf(VectorStoreException.class);
        verifyNoInteractions(client, model);
    }

    @Test
    void refusesReservedAliasEvenBeforeFirstReindex() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment().withProperty("nebula.ai.rag.indexing.reindex.vector-alias", "books"));
            context.registerBean(SpringAIVectorStoreService.class, () -> service);
            context.refresh();
            assertThatThrownBy(() -> service.createCollection(2)).isInstanceOf(VectorStoreException.class)
                    .hasMessageContaining("别名");
            verifyNoInteractions(client, model);
        }
    }

    @Test
    void resolvesAliasesForReadsButRefusesClearAndCreate() {
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of(alias("physical"))));
        when(client.collectionExistsAsync("physical")).thenReturn(immediateFuture(true));
        assertThat(service.collectionExists()).isTrue();
        assertThatThrownBy(() -> service.createCollection(2)).hasMessageContaining("别名");
        properties.setClearCollection("books");
        assertThatThrownBy(service::clear).hasMessageContaining("别名");
        properties.setClearCollection("physical");
        assertThatThrownBy(service("physical", true)::clear).hasMessageContaining("别名");
        verify(client, never()).createCollectionAsync(anyString(), any(VectorParams.class));
        verify(client, never()).scrollAsync(any());
        verifyNoInteractions(model);
    }

    @Test
    void existenceRequiresStableTargetAndSuccessfulRead() {
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of(alias("a"))))
                .thenReturn(immediateFuture(List.of(alias("b"))));
        when(client.collectionExistsAsync("a")).thenReturn(immediateFuture(true));
        when(client.collectionExistsAsync("b")).thenReturn(Futures.immediateFailedFuture(
                Status.PERMISSION_DENIED.asRuntimeException()));
        assertThatThrownBy(service::collectionExists).hasMessageContaining("切换");
        assertThatThrownBy(service::collectionExists).isInstanceOf(VectorStoreException.class)
                .hasRootCauseMessage("PERMISSION_DENIED");
        verifyNoInteractions(model);
    }

    @Test
    void concurrentCreateAndLostReplyRequireMatchingReadback() {
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of()));
        when(client.collectionExistsAsync("books")).thenReturn(immediateFuture(false));
        when(client.createCollectionAsync(eq("books"), any(VectorParams.class)))
                .thenReturn(Futures.immediateFailedFuture(Status.ALREADY_EXISTS.asRuntimeException()))
                .thenReturn(Futures.immediateFailedFuture(Status.DEADLINE_EXCEEDED.asRuntimeException()));
        when(client.getCollectionInfoAsync("books")).thenReturn(immediateFuture(schema(Distance.Cosine)))
                .thenReturn(immediateFuture(schema(Distance.Cosine)))
                .thenReturn(Futures.immediateFailedFuture(Status.UNAVAILABLE.asRuntimeException()));

        assertThat(service.createCollection(2)).isTrue();
        assertThat(service.createCollection(2)).isTrue();
        assertThatThrownBy(() -> service.createCollection(2)).isInstanceOf(VectorStoreException.class)
                .hasRootCauseMessage("UNAVAILABLE");
        verify(client, times(3)).createCollectionAsync("books",
                VectorParams.newBuilder().setDistance(Distance.Cosine).setSize(2).build());
        verifyNoInteractions(model);
    }

    @Test
    void rejectsWrongDimensionAndUnsupportedSchemaBeforeQueryOrCreate() {
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of()));
        when(client.collectionExistsAsync("books")).thenReturn(immediateFuture(true));
        when(client.getCollectionInfoAsync("books")).thenReturn(immediateFuture(schema(Distance.Cosine)))
                .thenReturn(immediateFuture(schema(Distance.Dot)))
                .thenReturn(immediateFuture(CollectionInfo.getDefaultInstance()));
        assertThatThrownBy(() -> service.searchByVector(List.of(1d), 1)).hasMessageContaining("维度");
        assertThatThrownBy(() -> service.createCollection(2)).hasMessageContaining("余弦");
        assertThatThrownBy(() -> service.searchByVector(query, 1)).hasMessageContaining("余弦");
        verify(client, never()).createCollectionAsync(anyString(), any(VectorParams.class));
        verify(client, never()).queryAsync(any());
        verifyNoInteractions(model);
    }

    @Test
    void checksPhysicalAndBusinessIdsAndKeepsRawScore() {
        var uuid = UUID.fromString(new QdrantPointIdMapper("test").toPointId("business"));
        var point = Points.ScoredPoint.newBuilder().setId(PointIdFactory.id(uuid)).setScore(-0.5f)
                .putPayload("doc_content", ValueFactory.value("正文")).build();
        var mapped = point.toBuilder().putPayload("source_id", ValueFactory.value("business")).build();
        var conflict = mapped.toBuilder().putPayload("nebula_id", ValueFactory.value("other")).build();
        var wrongId = mapped.toBuilder().setId(PointIdFactory.id(UUID.randomUUID())).build();
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of()));
        when(client.getCollectionInfoAsync("books")).thenReturn(immediateFuture(schema(Distance.Cosine)));
        when(client.queryAsync(any())).thenReturn(immediateFuture(List.of(point))).thenReturn(immediateFuture(List.of(mapped)))
                .thenReturn(immediateFuture(List.of(conflict))).thenReturn(immediateFuture(List.of(wrongId)));
        var result = service("books", false).searchByVector(query, 1);
        assertThat(result.getDocumentIds()).containsExactly(uuid.toString());
        assertThat(result.getMaxScore()).isEqualTo(-0.5);
        assertThat(service.searchByVector(query, 1).getDocumentIds()).containsExactly("business");
        assertThatThrownBy(() -> service.searchByVector(query, 1)).hasMessageContaining("身份冲突");
        assertThatThrownBy(() -> service.searchByVector(query, 1)).hasMessageContaining("身份冲突");
        verifyNoInteractions(model);
    }

    @Test
    void exactCountDoesNotNarrowToIntOrDelete() {
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of()));
        when(client.countAsync(eq("books"), any(), eq(true))).thenReturn(immediateFuture(2147483648L));
        assertThat(service.count()).isEqualTo(2147483648L);
        assertThat(service.count(null)).isEqualTo(2147483648L);
        assertThat(service.count(Map.of("key", true))).isEqualTo(2147483648L);
        verify(client, never()).deleteAsync(anyString(), any(Common.Filter.class));
        verify(client, never()).deleteAsync(anyString(), anyList());
        verifyNoInteractions(model);
    }

    @Test
    void clearUsesPhysicalPointIdsAndStopsOnUnconfirmedBatch() {
        properties.setClearCollection("books");
        var id = PointIdFactory.id(42L);
        when(client.listAliasesAsync()).thenReturn(immediateFuture(List.of()));
        when(client.countAsync(eq("books"), any(), eq(true))).thenReturn(immediateFuture(1L));
        when(client.scrollAsync(any())).thenReturn(immediateFuture(Points.ScrollResponse.newBuilder()
                .addResult(Points.RetrievedPoint.newBuilder().setId(id)).build()));
        when(client.deleteAsync("books", List.of(id))).thenReturn(immediateFuture(Points.UpdateResult.newBuilder()
                .setStatus(Points.UpdateStatus.Acknowledged).build()));
        assertThatThrownBy(service::clear).hasMessageContaining("未确认批次 1").hasMessageContaining("Acknowledged");
        verify(client).deleteAsync("books", List.of(id));
        verifyNoInteractions(model);
    }
}
