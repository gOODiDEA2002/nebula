package io.nebula.ai.spring.vectorstore;

import com.google.common.util.concurrent.Futures;
import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
import io.nebula.ai.core.model.Document;
import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.spring.config.VectorStoreProperties;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.grpc.Collections.AliasDescription;
import io.qdrant.client.grpc.Common;
import io.qdrant.client.grpc.Points;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeVectorOperationsTest {

    private final QdrantClient client = mock(QdrantClient.class);
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final QdrantPointIdMapper mapper = new QdrantPointIdMapper("test.collection");
    private final VectorStore store = QdrantVectorStoreFactory.create(
            client, model, "test", false, true, mapper.getNamespaceName(), "source_id");
    private final SpringAIVectorStoreService service = service(store);

    private SpringAIVectorStoreService service(VectorStore store) {
        return new SpringAIVectorStoreService(store, mock(EmbeddingService.class), new VectorStoreProperties());
    }

    @Test
    void retrievesByMappedPointIdWithoutSimilarityOrEmbedding() {
        var point = PointIdFactory.id(UUID.fromString(mapper.toPointId("doc'42")));
        var stored = Points.RetrievedPoint.newBuilder().setId(point)
                .putPayload("doc_content", ValueFactory.value("正文"))
                .putPayload("source_id", ValueFactory.value("doc'42"))
                .putPayload("id", ValueFactory.value("另一个 ID")).build();
        when(client.retrieveAsync(eq("test"), eq(List.of(point)), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(stored)));

        Document result = service.get("doc'42");

        assertThat(result.getId()).isEqualTo("doc'42");
        assertThat(result.getContent()).isEqualTo("正文");
        assertThat(result.getMetadata()).containsEntry("id", "另一个 ID");
        assertThat(service.getCollectionName()).isEqualTo("test");
        verifyNoInteractions(model);
    }

    @Test
    void unsupportedStoreIsNotMutatedOrSearched() {
        VectorStore custom = mock(VectorStore.class);
        var unsupported = service(custom);

        assertThatThrownBy(() -> unsupported.update(Document.simple("id", "正文")))
                .isInstanceOf(VectorStoreException.class);
        assertThatThrownBy(() -> unsupported.deleteByFilter(Map.of("type", "order")))
                .isInstanceOf(VectorStoreException.class);
        assertThatThrownBy(() -> unsupported.get("id")).isInstanceOf(VectorStoreException.class);
        assertThat(unsupported.getAll(List.of())).isEmpty();
        verifyNoInteractions(custom);
    }

    @Test
    void emptyFilterNeverReachesBackend() {
        assertThatThrownBy(() -> service.deleteByFilter(Map.of())).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client, model);
    }

    private void emptyPreflight() {
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of()));
        when(client.retrieveAsync(anyString(), anyList(), any(Points.WithPayloadSelector.class),
                any(Points.WithVectorsSelector.class), isNull())).thenReturn(Futures.immediateFuture(List.of()));
    }

    @Test
    void embeddingFailureCannotDeleteTheOldPoint() {
        emptyPreflight();
        when(model.embed(anyList(), any(), any())).thenThrow(new IllegalStateException("模型不可用"));
        assertThatThrownBy(() -> service.update(Document.simple("old", "变更")))
                .isInstanceOf(VectorStoreException.class);
        verify(model).embed(anyList(), any(), any());
        verify(client, never()).upsertAsync(anyString(), anyList());
        verify(client, never()).deleteAsync(anyString(), anyList());
    }

    @Test
    void unmappedUsesThePhysicalUuidAndRejectsMismatches() {
        var plain = service(QdrantVectorStoreFactory.create(client, model, "other", false, false, null, null));
        UUID uuid = UUID.randomUUID();
        var id = PointIdFactory.id(uuid);
        var point = Points.RetrievedPoint.newBuilder().setId(id)
                .putPayload("doc_content", ValueFactory.value("old"))
                .putPayload("category", ValueFactory.value(true));
        when(client.retrieveAsync(eq("other"), eq(List.of(id)), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(point.build())))
                .thenReturn(Futures.immediateFuture(List.of(point.putPayload("nebula_id", ValueFactory.value("another")).build())))
                .thenReturn(Futures.immediateFuture(List.of()));

        assertThat(plain.get(uuid.toString()).getMetadata()).containsEntry("category", true);
        assertThatThrownBy(() -> plain.exists(uuid.toString())).isInstanceOf(VectorStoreException.class)
                .hasMessageContaining("身份冲突");
        assertThat(plain.get(uuid.toString())).isNull();
        assertThatThrownBy(() -> plain.update(Document.simple("not-a-uuid", "正文")))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(model);
    }

    @Test
    void reindexingSharesTheWriteMappingButUsesItsOwnPhysicalCollection() {
        emptyPreflight();
        var factory = new QdrantIndexTargetFactory(client, model, mock(EmbeddingService.class),
                new VectorStoreProperties(), true, mapper.getNamespaceName(), "source_id");
        DocumentChunk chunk = new DocumentChunk();
        chunk.setId("chapter-1");
        chunk.setContent("第一章");
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
        when(client.upsertAsync(eq("generation-2"), anyList())).thenAnswer(call -> {
            List<Points.PointStruct> points = call.getArgument(1);
            var point = points.getFirst();
            assertThat(point.getId().getUuid()).isEqualTo(mapper.toPointId(chunk.getId()));
            assertThat(point.getPayloadOrThrow("source_id").getStringValue()).isEqualTo(chunk.getId());
            return Futures.immediateFuture(Points.UpdateResult.newBuilder().setStatus(Points.UpdateStatus.Completed).build());
        });

        factory.sinkFor("generation-2").upsert("book", List.of(chunk));
        verify(client).upsertAsync(eq("generation-2"), anyList());
    }

    private Points.RetrievedPoint stored(Points.PointStruct point) {
        return Points.RetrievedPoint.newBuilder().setId(point.getId()).putAllPayload(point.getPayloadMap())
                .setVectors(Points.VectorsOutput.newBuilder().setVector(Points.VectorOutput.newBuilder()
                        .setDense(point.getVectors().getVector().getDense()))).build();
    }

    @Test
    void acknowledgementLossRechecksTheExactWriteWithoutDeletingOrReplaying() {
        emptyPreflight();
        var saved = new AtomicReference<Points.RetrievedPoint>();
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of()));
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
        when(client.upsertAsync(eq("test"), anyList())).thenAnswer(call -> {
            List<Points.PointStruct> points = call.getArgument(1);
            saved.compareAndSet(null, stored(points.getFirst()));
            return Futures.immediateFailedFuture(new TimeoutException());
        });
        var doc = Document.simple("doc", "first").withMetadata(Map.of("revision", 7));
        var id = PointIdFactory.id(UUID.fromString(mapper.toPointId(doc.getId())));
        when(client.retrieveAsync(eq("test"), eq(id), eq(true), eq(true), isNull()))
                .thenAnswer(call -> Futures.immediateFuture(List.of(saved.get())));

        assertThat(service.update(doc)).isTrue();
        var original = saved.get();
        for (var wrong : List.of(original.toBuilder().clearVectors().build(),
                original.toBuilder().setId(PointIdFactory.id(UUID.randomUUID())).build(),
                original.toBuilder().putPayload("extra", ValueFactory.value(1)).build(),
                original.toBuilder().putPayload("revision", ValueFactory.value("7")).build(),
                original.toBuilder().putPayload("revision", ValueFactory.list(List.of(ValueFactory.value(7)))).build(),
                original.toBuilder().setVectors(Points.VectorsOutput.newBuilder().setVector(
                        Points.VectorOutput.newBuilder().setDense(Points.DenseVector.newBuilder().addData(1)))).build())) {
            saved.set(wrong);
            assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class)
                    .hasMessageContaining("结果未知").hasRootCauseInstanceOf(TimeoutException.class);
        }
        saved.set(original);
        assertThatThrownBy(() -> service.update(Document.simple("doc", "second")))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("结果未知");
        verify(client, times(8)).upsertAsync(eq("test"), anyList());
        verify(model, times(8)).embed(anyList(), any(), any());
        verify(client, never()).deleteAsync(anyString(), anyList());
    }

    @Test
    void confirmedAndRefusedWritesNeverNeedToReadBackAndNonFiniteVectorsAreNotSent() {
        emptyPreflight();
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of()));
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0}))
                .thenReturn(List.of(new float[]{0, 1})).thenReturn(List.of(new float[]{Float.NaN, 0}));
        when(client.upsertAsync(eq("test"), anyList())).thenReturn(Futures.immediateFuture(Points.UpdateResult
                        .newBuilder().setStatus(Points.UpdateStatus.Completed).build()))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.newBuilder()
                        .setStatus(Points.UpdateStatus.ClockRejected).build()));
        var doc = Document.simple("doc", "fixed");
        assertThat(service.update(doc)).isTrue();
        assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class)
                .hasMessageContaining("更新向量文档失败").hasRootCauseMessage("Qdrant 拒绝更新: ClockRejected");
        assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class)
                .hasRootCauseMessage("Qdrant 向量包含非有限值");
        verify(client, times(9)).listAliasesAsync();
        verify(client, times(3)).retrieveAsync(eq("test"), anyList(), any(Points.WithPayloadSelector.class),
                any(Points.WithVectorsSelector.class), isNull());
        verify(client, times(2)).upsertAsync(eq("test"), anyList());
        verifyNoMoreInteractions(client);
    }

    @Test
    void aliasSwitchAndReadErrorsCannotConfirmAnUncertainWrite() {
        emptyPreflight();
        var first = AliasDescription.newBuilder().setAliasName("test").setCollectionName("first").build();
        var next = first.toBuilder().setCollectionName("next").build();
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(next)));
        var saved = new AtomicReference<Points.RetrievedPoint>();
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
        when(client.upsertAsync(eq("first"), anyList())).thenAnswer(call -> {
            List<Points.PointStruct> points = call.getArgument(1);
            saved.set(stored(points.getFirst()));
            return Futures.immediateFuture(Points.UpdateResult.newBuilder()
                    .setStatus(Points.UpdateStatus.WaitTimeout).build());
        });
        when(client.retrieveAsync(eq("first"), any(Common.PointId.class), eq(true), eq(true), isNull()))
                .thenAnswer(call -> Futures.immediateFuture(List.of(saved.get())));
        var doc = Document.simple("doc", "value");
        assertThatThrownBy(() -> service.update(doc)).hasMessageContaining("结果未知")
                .satisfies(e -> assertThat(e.getCause().getSuppressed()[0]).hasMessageContaining("目标集合已切换"));
        when(client.upsertAsync(eq("next"), anyList())).thenReturn(Futures.immediateFailedFuture(new TimeoutException()));
        when(client.retrieveAsync(eq("next"), any(Common.PointId.class), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("read failed")));
        assertThatThrownBy(() -> service.update(doc)).hasMessageContaining("结果未知")
                .hasRootCauseInstanceOf(TimeoutException.class)
                .satisfies(e -> assertThat(e.getCause().getSuppressed()[0]).hasRootCauseMessage("read failed"));
    }

    @Test
    void failedReadUnexpectedPointAndAliasSwitchAbortBeforeEmbeddingOrDeletion() {
        var first = AliasDescription.newBuilder().setAliasName("test").setCollectionName("first").build();
        var next = first.toBuilder().setCollectionName("next").build();
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(next)));
        var unexpected = Points.RetrievedPoint.newBuilder().setId(PointIdFactory.id(UUID.randomUUID())).build();
        when(client.retrieveAsync(eq("first"), anyList(), any(Points.WithPayloadSelector.class),
                any(Points.WithVectorsSelector.class), isNull()))
                .thenReturn(Futures.immediateFailedFuture(new TimeoutException()))
                .thenReturn(Futures.immediateFuture(List.of(unexpected)))
                .thenReturn(Futures.immediateFuture(List.of()));
        assertThatThrownBy(() -> service.add(Document.simple("doc", "正文"))).hasRootCauseInstanceOf(TimeoutException.class);
        assertThatThrownBy(() -> service.delete("doc")).hasMessageContaining("未请求");
        assertThatThrownBy(() -> service.deleteAll(List.of("doc"))).hasMessageContaining("目标集合已切换");
        verifyNoInteractions(model);
        verify(client, never()).upsertAsync(anyString(), anyList());
        verify(client, never()).deleteAsync(anyString(), anyList());
    }

    @Test
    void conflictingPhysicalIdsAndShortUuidsFailBeforeFirstRequest() {
        var plain = service(QdrantVectorStoreFactory.create(client, model, "other", false, false, null, null));
        String id = "BABABABA-1111-2222-3333-444444444444";
        var first = Document.simple(id, "正文");
        var bad = Document.simple("1-1-1-1-1", "错误");
        var second = Document.simple(id.toLowerCase(java.util.Locale.ROOT), "冲突");
        assertThatThrownBy(() -> plain.addAll(List.of(first, second))).hasMessageContaining("冲突写入");
        assertThatThrownBy(() -> plain.addAllAsync(List.of(first, bad)).join()).hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plain.addAsync(bad).join()).hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plain.upsertChecked(List.of(first, bad), ignored -> fail("不应写入")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plain.deleteAll(List.of(id, bad.getId()))).hasRootCauseInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client, model);
    }

    @Test
    void invalidFilterDoesNotCallStorage() {
        Map<String, Object> nullable = new HashMap<>();
        nullable.put("key", null);
        for (var filter : List.<Map<String, Object>>of(nullable, Map.of(" ", 7), Map.of("$or", 1),
                Map.of("nested.path", false), Map.of("nested[]", "x"), Map.of("\"key\"", 7),
                Map.of("list", List.of("x")), Map.of("bad", Double.NaN))) {
            assertThatThrownBy(() -> service.deleteByFilter(filter)).isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(client, model);
    }

    @Test
    void aliasChangeBetweenCountAndDeleteAbortsWithoutTouchingEitherTarget() {
        var first = AliasDescription.newBuilder().setAliasName("test").setCollectionName("first").build();
        var next = first.toBuilder().setCollectionName("next").build();
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(next)));
        when(client.countAsync(eq("first"), any(), eq(true))).thenReturn(Futures.immediateFuture(42L));

        assertThatThrownBy(() -> service.deleteByFilter(Map.of("key", 7)))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("目标集合已切换");
        verify(client, never()).deleteAsync(anyString(), any(Common.Filter.class));
    }

    @Test
    void aliasSwitchDuringDeletionIsReportedWithTheOriginalCount() {
        var first = AliasDescription.newBuilder().setAliasName("test").setCollectionName("first").build();
        var next = first.toBuilder().setCollectionName("next").build();
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(first)))
                .thenReturn(Futures.immediateFuture(List.of(next)));
        when(client.countAsync(eq("first"), any(), eq(true))).thenReturn(Futures.immediateFuture(12L))
                .thenReturn(Futures.immediateFuture(0L));
        when(client.deleteAsync(eq("first"), any(Common.Filter.class))).thenReturn(Futures.immediateFuture(
                Points.UpdateResult.newBuilder().setStatus(Points.UpdateStatus.Completed).build()));

        assertThatThrownBy(() -> service.deleteByFilter(Map.of("category", "a'b", "revision", 7)))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("目标集合已切换").hasMessageContaining("12");
        verify(client).deleteAsync(eq("first"), any(Common.Filter.class));
        verify(client, never()).deleteAsync(eq("next"), any(Common.Filter.class));
    }

    @Test
    void refusesOverflowAndRequiresCompletedStatus() {
        when(client.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of()));
        when(client.countAsync(eq("test"), any(), eq(true))).thenReturn(Futures.immediateFuture(2147483648L))
                .thenReturn(Futures.immediateFuture(10_001L));
        when(client.deleteAsync(eq("test"), any(Common.Filter.class))).thenReturn(Futures.immediateFuture(
                Points.UpdateResult.newBuilder().setStatus(Points.UpdateStatus.Acknowledged).build()));

        assertThatThrownBy(() -> service.deleteByFilter(Map.of("key", 7)))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("超出范围");
        verify(client, never()).deleteAsync(anyString(), any(Common.Filter.class));
        assertThatThrownBy(() -> service.deleteByFilter(Map.of("key", 7)))
                .isInstanceOf(VectorStoreException.class).hasMessageContaining("未确认").hasMessageContaining("10001");
        verify(client).deleteAsync(eq("test"), any(Common.Filter.class));
    }
}
