package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
import io.nebula.ai.core.model.Document;
import io.nebula.ai.core.model.SearchRequest;
import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.rag.index.IndexSinkException;
import io.nebula.ai.rag.index.VectorStoreIndexSink;
import io.nebula.ai.spring.config.VectorStoreProperties;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.VectorsFactory;
import io.qdrant.client.grpc.Points;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.InitializingBean;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 仅连接显式指定的测试实例。每个用例独占随机集合并在结束后释放。 */
class NativeVectorStoreIntegrationTest {

    private final String collection = "nebula-" + UUID.randomUUID();
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final AtomicBoolean rejectEmbedding = new AtomicBoolean();

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_CHROMA_URL", matches = ".+")
    void ragReplacesChromaChunksAndReportsOnlyConfirmedIds() throws Exception {
        var api = spy(ChromaApi.builder().baseUrl(System.getenv("NEBULA_TEST_CHROMA_URL")).build());
        var store = new NativeChromaVectorStore(api, model, collection, true);
        var service = service(store);
        var sink = new VectorStoreIndexSink(service);
        store.afterPropertiesSet();
        try {
            var first = new DocumentChunk();
            first.setId("doc#0");
            first.setContent("v1");
            first.setTitle("old");
            first.addMetadata("revision", 1);
            var second = new DocumentChunk();
            second.setId("doc#1");
            second.setContent("v1b");
            when(model.embed(anyList(), any(), any()))
                    .thenReturn(List.of(new float[]{1, 0, 0, 0}))
                    .thenThrow(new IllegalStateException("嵌入失败"))
                    .thenReturn(List.of(new float[]{0, 1, 0, 0}));
            assertThatThrownBy(() -> sink.upsert("doc", List.of(first, second)))
                    .isInstanceOfSatisfying(IndexSinkException.class,
                            error -> assertThat(error.getSucceededIds()).containsExactly("doc#0"));
            verify(api).upsertEmbeddings(any(), any(), any(), any());
            assertThat(service.count()).isOne();
            sink.upsert("doc", List.of(first, second));
            assertThat(service.count()).isEqualTo(2);

            first.setContent("v2");
            first.setTitle(null);
            first.addMetadata("revision", 2);
            clearInvocations(api, model);
            doAnswer(call -> {
                call.callRealMethod();
                throw new RuntimeException(new java.io.IOException("确认丢失"));
            }).when(api).upsertEmbeddings(any(), any(), any(), any());
            sink.upsert("doc", List.of(first));
            verify(model).embed(anyList(), any(), any());
            verify(api).upsertEmbeddings(any(), any(), any(), any());
            verify(api, times(2)).getEmbeddings(any(), any(), any(), any());
            verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
            var old = Map.<String, Object>of("title", "old");
            assertThat(service.searchByVector(List.of(0d, 1d, 0d, 0d), 2, old).getDocumentIds()).isEmpty();
            assertThat(service.count(old)).isZero();
            assertThat(service.deleteByFilter(old)).isZero();
            assertThat(service.count(Map.of("revision", 2))).isOne();
            assertThat(service.get("doc#0").getContent()).isEqualTo("v2");

            first.setMetadata(Map.of());
            sink.upsert("doc", List.of(first));
            assertThat(service.get("doc#0").getMetadata())
                    .containsOnlyKeys("nebula_id", "nebula_created_at", "nebula_updated_at", "docId");
            assertThat(service.count()).isEqualTo(2);
        } finally {
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_CHROMA_URL", matches = ".+")
    void chromaReplacesMetadataAndVerifiesLostAcknowledgement() throws Exception {
        var api = spy(ChromaApi.builder().baseUrl(System.getenv("NEBULA_TEST_CHROMA_URL")).build());
        var store = new NativeChromaVectorStore(api, model, collection, true);
        var service = service(store);
        store.afterPropertiesSet();
        try {
            when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
            assertThat(service.update(Document.simple("id", "first").withMetadata(
                    Map.of("region", "a", "source", "old", "revision", 1, "active", true)))).isTrue();
            clearInvocations(api);
            when(model.embed(anyList(), any(), any())).thenAnswer(call -> {
                List<org.springframework.ai.document.Document> docs = call.getArgument(0);
                assertThat(docs.getFirst().getMetadata()).doesNotContainKey("source");
                return List.of(new float[]{0, 1, 0, 0});
            });
            long start = System.nanoTime();
            assertThat(service.update(Document.simple("id", "second").withMetadata(
                    Map.of("region", "b", "revision", 2, "active", true)))).isTrue();
            double millis = (System.nanoTime() - start) / 1_000_000d;
            verify(api, times(2)).getEmbeddings(any(), any(), any(), any());
            verify(api, times(3)).getCollection(any(), any(), any());
            var doc = service.get("id");
            assertThat(doc.getContent()).isEqualTo("second");
            assertThat(doc.getMetadata()).doesNotContainKey("source").containsEntry("region", "b");
            verify(api).upsertEmbeddings(any(), any(), any(), any());
            System.out.printf("chroma-update upserts=1 documentReads=2 collectionChecks=3 elapsedMs=%.3f%n", millis);
            var target = api.getCollection("SpringAiTenant", "SpringAiDatabase", collection);
            var raw = api.getEmbeddings("SpringAiTenant", "SpringAiDatabase", target.id(),
                    new ChromaApi.GetEmbeddingsRequest(List.of("id"), null, 1, 0,
                            List.of(ChromaApi.QueryRequest.Include.EMBEDDINGS)));
            assertThat(raw.embeddings().getFirst()).containsExactly(0, 1, 0, 0);
            var old = Map.<String, Object>of("source", "old");
            assertThat(service.searchByVector(List.of(0d, 1d, 0d, 0d), 1, old).getDocumentIds()).isEmpty();
            assertThat(service.count(old)).isZero();
            assertThat(service.deleteByFilter(old)).isZero();
            assertThat(service.count(Map.of("region", "b", "revision", 2, "active", true))).isOne();

            clearInvocations(api);
            doAnswer(call -> {
                call.callRealMethod();
                throw new RuntimeException(new java.io.IOException("确认丢失"));
            }).when(api).upsertEmbeddings(any(), any(), any(), any());
            assertThat(service.update(Document.simple("id", "third"))).isTrue();
            verify(api).upsertEmbeddings(any(), any(), any(), any());
            verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
            assertThat(service.get("id").getMetadata()).containsOnlyKeys("nebula_id", "nebula_created_at", "nebula_updated_at");
        } finally {
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_CHROMA_URL", matches = ".+")
    void chroma() throws Exception {
        ChromaApi api = spy(ChromaApi.builder().baseUrl(System.getenv("NEBULA_TEST_CHROMA_URL")).build());
        var store = new NativeChromaVectorStore(api, model, collection, true);
        var service = service(store);
        assertThat(service.collectionExists()).isFalse();
        assertThatThrownBy(() -> service.createCollection(4)).isInstanceOf(VectorStoreException.class);
        assertThat(service.collectionExists()).isFalse();
        verifyNoInteractions(model);
        store.afterPropertiesSet();
        var other = new NativeChromaVectorStore(api, model, collection + "-control", true);
        try {
            other.afterPropertiesSet();
            exerciseNativeOperations(store, other);
            exercise(store, () -> clearInvocations(api),
                    () -> verify(api, times(8)).getEmbeddings(anyString(), anyString(), anyString(), any()));
        } finally {
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection);
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection + "-control");
        }
        assertThat(service.collectionExists()).isFalse();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_QDRANT_PORT", matches = "[0-9]+")
    void qdrant() throws Exception {
        int port = Integer.parseInt(System.getenv("NEBULA_TEST_QDRANT_PORT"));
        try (QdrantClient client = spy(new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", port, false)
                .withTimeout(Duration.ofSeconds(30)).build()))) {
            var store = QdrantVectorStoreFactory.create(client, model, collection, false,
                    true, "integration.nebula", "source_id");
            var service = service(store);
            assertThat(service.collectionExists()).isFalse();
            assertThat(service.createCollection(4)).isTrue();
            try {
                assertThat(service.createCollection(4)).isTrue();
                assertThatThrownBy(() -> service.createCollection(2)).isInstanceOf(VectorStoreException.class);
                var other = QdrantVectorStoreFactory.create(client, model, collection + "-control", false,
                        true, "integration.nebula", "source_id");
                assertThat(service(other).createCollection(4)).isTrue();
                verifyNoInteractions(model);
                ((InitializingBean) store).afterPropertiesSet();
                ((InitializingBean) other).afterPropertiesSet();
                exerciseNativeOperations(store, other);
                assertThat(service.createCollection(4)).isTrue();
                checkScalarEquality(store);
                exercise(store, () -> clearInvocations(client),
                        () -> verify(client, times(8)).retrieveAsync(eq(collection), anyList(), isNull()));
            } finally {
                client.deleteCollectionAsync(collection).get();
                client.deleteCollectionAsync(collection + "-control").get();
            }
            assertThat(service.collectionExists()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_QDRANT_PORT", matches = "[0-9]+")
    void qdrantVerifiesOnlyExactVectorsAfterLostAcknowledgement(boolean mapped) throws Exception {
        int port = Integer.parseInt(System.getenv("NEBULA_TEST_QDRANT_PORT"));
        try (var client = spy(new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", port, false)
                .withTimeout(Duration.ofSeconds(30)).build()))) {
            var store = QdrantVectorStoreFactory.create(client, model, collection, false,
                    mapped, "integration.nebula", "source_id");
            var service = service(store);
            service.createCollection(4);
            try {
                String id = mapped ? "original" : UUID.randomUUID().toString();
                var doc = Document.simple(id, "fixed").withMetadata(Map.of("revision", 7, "long", 42L,
                        "tags", List.of("a", "b"), "nested", Map.of("enabled", true, "data", new int[]{2, 3}),
                        "value", 0.25f, "score", 0.75d));
                var point = PointIdFactory.id(UUID.fromString(mapped
                        ? new QdrantPointIdMapper("integration.nebula").toPointId(id) : id));
                when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
                assertThat(service.add(doc)).isTrue();
                var old = client.retrieveAsync(collection, point, true, true, null).get().getFirst();
                assertThat(service.update(doc)).isTrue();
                var updated = client.retrieveAsync(collection, point, true, true, null).get().getFirst();
                assertThat(updated.getPayloadMap()).isEqualTo(old.getPayloadMap());
                assertThat(updated.getVectors()).isEqualTo(old.getVectors());
                clearInvocations(client, model);
                when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{0, 1, 0, 0}))
                        .thenReturn(List.of(new float[]{0, 1, 0, 0})).thenReturn(List.of(new float[]{0, 2, 0, 0}));
                doThrow(new RuntimeException(new java.io.IOException("未发送"))).doAnswer(call -> {
                    ((java.util.concurrent.Future<?>) call.callRealMethod()).get();
                    throw new RuntimeException(new java.io.IOException("确认丢失"));
                }).when(client).upsertAsync(eq(collection), anyList());
                assertThatThrownBy(() -> service.update(doc)).hasMessageContaining("结果未知");
                assertThat(service.update(doc)).isTrue();
                assertThatThrownBy(() -> service.update(doc)).hasMessageContaining("结果未知");
                verify(client, times(3)).upsertAsync(eq(collection), anyList());
                verify(client, times(3)).retrieveAsync(eq(collection), eq(point), eq(true), eq(true), isNull());
                verify(model, times(3)).embed(anyList(), any(), any());
            } finally {
                client.deleteCollectionAsync(collection).get();
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_CHROMA_URL", matches = ".+")
    void chromaTextFilterMatchesNativeOperations() throws Exception {
        var api = spy(ChromaApi.builder().baseUrl(System.getenv("NEBULA_TEST_CHROMA_URL")).build());
        var store = new NativeChromaVectorStore(api, model, collection, true);
        store.afterPropertiesSet();
        try {
            checkTextFilters(service(store), () -> clearInvocations(api),
                    () -> verify(api).queryCollection(anyString(), anyString(), anyString(), any()));
        } finally {
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_QDRANT_PORT", matches = "[0-9]+")
    void qdrantTextFilterMatchesNativeOperations() throws Exception {
        int port = Integer.parseInt(System.getenv("NEBULA_TEST_QDRANT_PORT"));
        try (var client = spy(new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", port, false).build()))) {
            var service = service(QdrantVectorStoreFactory.create(client, model, collection, false,
                    true, "integration.nebula", "source_id"));
            service.createCollection(4);
            try {
                checkTextFilters(service, () -> clearInvocations(client),
                        () -> verify(client).searchAsync(any(Points.SearchPoints.class)));
                assertThat(service.search("q", 2, Map.of("large", "9007199254740993")).getDocumentIds())
                        .containsExactly("text");
                assertThat(service.search("q", 2, Map.of("large", 9007199254740993L)).getDocumentIds()).isEmpty();
                clearInvocations(model);
                assertThatThrownBy(() -> service.search("q", 2, Map.of("a.b", "x")))
                        .isInstanceOf(VectorStoreException.class);
                verifyNoInteractions(model);
            } finally {
                client.deleteCollectionAsync(collection).get();
            }
        }
    }

    private void checkTextFilters(SpringAIVectorStoreService service, Runnable resetClient, Runnable verifyQuery) {
        when(model.embed(anyString())).thenReturn(new float[]{1, 0, 0, 0});
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0.3f, 0, 0}))
                .thenReturn(List.of(new float[]{1, 0, 0, 0}));
        String label = "O'Brien\\文档\"";
        service.add(Document.simple("typed", "原生").withMetadata(Map.of(
                "revision", 7, "live", true, "price", 2.5, "label", label)));
        service.add(Document.simple("text", "字符串").withMetadata(Map.of(
                "revision", "7", "live", "true", "price", "2.5", "large", 9007199254740993L)));

        var all = service.search("q", 2, Map.of());
        assertThat(all.getDocumentIds()).containsExactly("text", "typed");
        var expected = all.getDocuments().getLast();
        clearInvocations(model);
        resetClient.run();
        var hit = service.search("q", 1, Map.of("revision", 7));
        assertThat(hit.getDocumentIds()).containsExactly("typed");
        verify(model).embed("q");
        verifyQuery.run();
        assertThat(hit.getQuery()).isEqualTo("q");
        assertThat(hit.getFirst().getContent()).isEqualTo("原生");
        assertThat(hit.getFirst().getMetadata()).isEqualTo(expected.getMetadata());
        assertThat(hit.getFirst().getScore()).isEqualTo(expected.getScore());

        for (var filter : List.<Map<String, Object>>of(Map.of("revision", 7L), Map.of("live", true),
                Map.of("price", 2.5), Map.of("price", 2.5f), Map.of("label", label, "live", true))) {
            checkMatches(service, filter, "typed");
        }
        for (var filter : List.<Map<String, Object>>of(Map.of("revision", "7"), Map.of("live", "true"),
                Map.of("price", "2.5"))) {
            checkMatches(service, filter, "text");
        }
        checkMatches(service, Map.of("revision", 7, "live", "true"));
        var request = SearchRequest.builder().query("q").topK(2).filter(Map.of("live", true));
        assertThat(service.searchAsync(request.build()).join().getDocumentIds()).containsExactly("typed");
        for (double threshold : List.of(expected.getScore(), Math.nextUp(expected.getScore()), 0.99)) {
            var control = service.search("q", 2, threshold).getDocumentIds().stream().filter("typed"::equals).toList();
            assertThat(service.search(request.similarityThreshold(threshold).build()).getDocumentIds()).isEqualTo(control);
        }
        assertThat(service.deleteByFilter(Map.of("revision", 7))).isOne();
        assertThat(service.search("q", 2).getDocumentIds()).containsExactly("text");
    }

    private void checkMatches(SpringAIVectorStoreService service, Map<String, Object> filter, String... ids) {
        assertThat(service.search("q", 2, filter).getDocumentIds()).containsExactly(ids);
        assertThat(service.searchByVector(List.of(1d, 0d, 0d, 0d), 2, filter).getDocumentIds()).containsExactly(ids);
        assertThat(service.count(filter)).isEqualTo(ids.length);
    }

    private SpringAIVectorStoreService service(VectorStore store) {
        var properties = new VectorStoreProperties();
        properties.setBatchSize(256);
        properties.setBatchDelayMs(0);
        properties.setRetryEnabled(false);
        properties.setClearCollection(collection);
        return new SpringAIVectorStoreService(store, mock(EmbeddingService.class), properties);
    }

    private void exerciseNativeOperations(VectorStore store, VectorStore control) {
        var service = service(store);
        var other = service(control);
        assertThat(service.collectionExists()).isTrue();
        assertThat(service.count()).isZero();
        assertThat(service.clear()).isTrue();
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
        other.add(Document.simple("sentinel", "保留"));
        service.add(Document.simple("closest", "最近").withMetadata(Map.of("type", "a")));
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{-1, 0, 0, 0}));
        service.add(Document.simple("far", "最远").withMetadata(Map.of("type", "b", "edition", 3)));
        service.add(Document.simple("tie", "同分").withMetadata(Map.of("type", "b", "edition", 4)));
        clearInvocations(model);

        var query = List.of(1d, 0d, 0d, 0d);
        assertThat(service.searchByVector(query, 1).getDocumentIds()).containsExactly("closest");
        var hits = service.searchByVector(query, 3, Map.of("type", "b"));
        assertThat(hits.getTotalFound()).isEqualTo(2);
        assertThat(hits.getDocumentIds()).containsExactlyInAnyOrder("far", "tie");
        assertThat(hits.getMaxScore()).isNegative().isEqualTo(hits.getMinScore());
        assertThat(service.searchByVector(query, 2, Map.of("type", "b", "edition", 3)).getDocumentIds())
                .containsExactly("far");
        assertThat(service.searchByVector(query, 2, Map.of("type", "c")).getTotalFound()).isZero();
        assertThatThrownBy(() -> service.searchByVector(List.of(1d, 0d), 1)).isInstanceOf(VectorStoreException.class);
        verifyNoInteractions(model);

        when(model.embed(anyList(), any(), any())).thenAnswer(call ->
                Collections.nCopies(((List<?>) call.getArgument(0)).size(), new float[]{0, 1, 0, 0}));
        service.addAll(IntStream.range(0, 1024).mapToObj(i -> Document.simple("batch-" + i, "批次")).toList());
        clearInvocations(model);
        assertThat(service.count()).isEqualTo(1027);
        assertThat(service.clear()).isTrue();
        assertThat(service.collectionExists()).isTrue();
        assertThat(service.count()).isZero();
        assertThat(other.count()).isOne();
        assertThat(other.get("sentinel").getContent()).isEqualTo("保留");
        verifyNoInteractions(model);
        service.add(Document.simple("rewrite", "清空后重新写入"));
        assertThat(service.get("rewrite").getContent()).isEqualTo("清空后重新写入");
        assertThat(service.clear()).isTrue();
    }

    private void checkScalarEquality(VectorStore store) {
        when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{0, 1, 0, 0}));
        var service = new SpringAIVectorStoreService(store, mock(EmbeddingService.class), new VectorStoreProperties());
        service.update(Document.simple("scalar", "标量").withMetadata(Map.of("tag", "x")));
        service.update(Document.simple("single", "单元素").withMetadata(Map.of("tag", List.of("x"))));
        service.update(Document.simple("multi", "多元素").withMetadata(Map.of("tag", List.of("x", "y"))));
        service.update(Document.simple("number", "数字").withMetadata(Map.of("value", 11)));
        service.update(Document.simple("string", "字符串").withMetadata(Map.of("value", "11")));

        clearInvocations(model);
        when(model.embed("q")).thenReturn(new float[]{0, 1, 0, 0});
        assertThat(service.search("q", 5, Map.of("tag", "x")).getDocumentIds()).containsExactly("scalar");
        clearInvocations(model);
        assertThat(service.count(Map.of("tag", "x"))).isOne();
        assertThat(service.count(Map.of("value", 11L))).isOne();
        assertThat(service.count(Map.of("value", "11"))).isOne();
        assertThat(service.deleteByFilter(Map.of("tag", "x"))).isOne();
        assertThat(service.deleteByFilter(Map.of("value", 11L))).isOne();
        assertThat(service.getAll(List.of("scalar", "single", "multi", "number", "string")))
                .extracting(Document::getId).containsExactly("single", "multi", "string");
        verifyNoInteractions(model);
    }

    private void exercise(VectorStore store, Runnable beforeRead, Runnable checkReads) {
        when(model.embed(anyList(), any(), any())).thenAnswer(invocation -> {
            if (rejectEmbedding.get()) {
                throw new IllegalStateException("模拟嵌入失败");
            }
            List<?> docs = invocation.getArgument(0);
            return Collections.nCopies(docs.size(), new float[]{0, 1, 0, 0});
        });
        VectorStoreProperties properties = new VectorStoreProperties();
        properties.setBatchSize(256);
        properties.setBatchDelayMs(0);
        properties.setRetryEnabled(false);
        var service = new SpringAIVectorStoreService(store, mock(EmbeddingService.class), properties);
        assertThat(service.getCollectionName()).isEqualTo(collection);

        assertThat(service.update(Document.simple("control", "旧值"))).isTrue();
        assertThat(service.update(Document.simple("control", "新值"))).isTrue();
        rejectEmbedding.set(true);
        assertThatThrownBy(() -> service.update(Document.simple("control", "错误值")))
                .isInstanceOf(VectorStoreException.class);
        assertThat(service.get("control").getContent()).isEqualTo("新值");
        rejectEmbedding.set(false);

        long before = service.count();
        Map<String, Object> filter = Map.of("category", "O'Brien", "revision", 7, "active", true);
        var records = IntStream.range(0, 10_001)
                .mapToObj(i -> Document.simple("row-" + i, "内容" + i).withMetadata(filter)).toList();
        assertThat(service.addAll(records)).isEqualTo(records.size());
        service.add(Document.simple("text", "字符串").withMetadata(
                Map.of("category", "O'Brien", "revision", "7", "active", true)));
        service.add(Document.simple("inactive", "未启用").withMetadata(
                Map.of("category", "O'Brien", "revision", 7, "active", false)));

        clearInvocations(model);
        beforeRead.run();
        var ids = records.subList(0, 1000).stream().map(Document::getId).toList();
        long start = System.nanoTime();
        var docs = service.getAll(ids);
        long elapsed = System.nanoTime() - start;
        assertThat(docs).extracting(Document::getId).containsExactlyElementsOf(ids);
        checkReads.run();
        System.out.printf("vector-read backend=%s ids=%d requests=8 elapsedMs=%.3f%n",
                store.getClass().getSimpleName(), docs.size(), elapsed / 1_000_000.0);

        assertThat(service.getAll(List.of("row-10000", "missing", "row-0", "row-10000")))
                .extracting(Document::getContent).containsExactly("内容10000", "内容0", "内容10000");
        assertThat(service.count()).isEqualTo(before + 10_003);
        assertThat(service.count(Map.of())).isEqualTo(before + 10_003);
        assertThat(service.count(filter)).isEqualTo(10_001);
        assertThat(service.count(Map.of("revision", "7"))).isOne();
        assertThat(service.count(Map.of("revision", 8))).isZero();
        assertThat(service.deleteByFilter(filter)).isEqualTo(10_001);
        assertThat(service.deleteByFilter(filter)).isZero();
        assertThat(service.exists("row-10000")).isFalse();
        assertThat(service.getAll(List.of("control", "text", "inactive")))
                .extracting(Document::getId).containsExactly("control", "text", "inactive");
        verifyNoInteractions(model);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_CHROMA_URL", matches = ".+")
    void identicalContentAndMetadataCannotConfirmAnUndeliveredEmbedding() throws Exception {
        var api = spy(ChromaApi.builder().baseUrl(System.getenv("NEBULA_TEST_CHROMA_URL")).build());
        var store = new NativeChromaVectorStore(api, model, collection, true);
        var service = service(store);
        store.afterPropertiesSet();
        try {
            var doc = Document.simple("original", "fixed");
            when(model.embed(anyList(), any(), any()))
                    .thenReturn(List.of(new float[]{1, 0, 0, 0}))
                    .thenReturn(List.of(new float[]{0.5f, 0.5f, 0, 0}))
                    .thenReturn(List.of(new float[]{0, 1, 0, 0}));
            assertThat(service.update(doc)).isTrue();
            assertThat(service.update(Document.simple("control", "other"))).isTrue();
            var query = List.of(0d, 1d, 0d, 0d);
            assertThat(service.searchByVector(query, 1).getDocumentIds()).containsExactly("control");
            clearInvocations(api, model);
            doThrow(new RuntimeException(new java.io.IOException("请求未送达")))
                    .doAnswer(call -> {
                        call.callRealMethod();
                        throw new RuntimeException(new java.io.IOException("确认丢失"));
                    }).when(api).upsertEmbeddings(any(), any(), any(), any());
            assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class)
                    .hasMessageContaining("结果未知").hasRootCauseMessage("请求未送达");
            assertThat(service.searchByVector(query, 1).getDocumentIds()).containsExactly("control");
            assertThat(service.update(doc)).isTrue();
            assertThat(service.searchByVector(query, 1).getDocumentIds()).containsExactly("original");
            verify(api, times(2)).upsertEmbeddings(any(), any(), any(), any());
            verify(api, times(4)).getEmbeddings(any(), any(), any(), any());
            verify(model, times(2)).embed(anyList(), any(), any());
            verify(api, never()).deleteEmbeddings(any(), any(), any(), any());
        } finally {
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection);
        }
    }


    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_CHROMA_URL", matches = ".+")
    void confirmedCosineReplacementAcceptsObservedRounding() throws Exception {
        var api = spy(ChromaApi.builder().baseUrl(System.getenv("NEBULA_TEST_CHROMA_URL")).build());
        var store = new NativeChromaVectorStore(api, model, collection, true);
        var service = service(store);
        store.afterPropertiesSet();
        try {
            var doc = Document.simple("original", "fixed");
            var vector = new float[]{0.1f, 0.12345678f, -1.2345678f, 120f, (float) Math.PI, 1.2345678e-5f};
            when(model.embed(anyList(), any(), any())).thenReturn(List.of(vector));
            assertThat(service.update(doc)).isTrue();
            verify(model).embed(anyList(), any(), any());
        } finally {
            api.deleteCollection("SpringAiTenant", "SpringAiDatabase", collection);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_QDRANT_PORT", matches = "[0-9]+")
    void nativeUuidUsesStoredSpellingForSearchAndRequestedSpellingForLookup() throws Exception {
        int port = Integer.parseInt(System.getenv("NEBULA_TEST_QDRANT_PORT"));
        try (var client = new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", port, false)
                .withTimeout(Duration.ofSeconds(30)).build())) {
            var service = service(QdrantVectorStoreFactory.create(client, model, collection, false, false, null, null));
            service.createCollection(4);
            try {
                String upper = "BABABABA-1111-2222-3333-444444444444";
                String lower = upper.toLowerCase(java.util.Locale.ROOT);
                when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
                assertThat(service.update(Document.simple(upper, "fixed"))).isTrue();
                assertThat(service.searchByVector(List.of(1d, 0d, 0d, 0d), 1).getDocumentIds()).containsExactly(upper);
                when(model.embed("q")).thenReturn(new float[]{1, 0, 0, 0});
                assertThat(service.search("q", 1, Map.of("nebula_id", upper)).getDocumentIds()).containsExactly(upper);
                assertThat(service.exists(lower)).isTrue();
                assertThat(service.getAll(List.of(lower, upper, lower))).extracting(Document::getId)
                        .containsExactly(lower, upper, lower);
            } finally {
                client.deleteCollectionAsync(collection).get();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"orig_doc_id", "source.id", "source[0]", "source\"id", "source\\id", "来源 ID"})
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_QDRANT_PORT", matches = "[0-9]+")
    void preflightUsesLiteralTopLevelIdentity(String field) throws Exception {
        int port = Integer.parseInt(System.getenv("NEBULA_TEST_QDRANT_PORT"));
        try (var client = new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", port, false).build())) {
            var store = QdrantVectorStoreFactory.create(client, model, collection, false,
                    true, "integration.nebula", field);
            var service = service(store);
            service.createCollection(4);
            try {
                String id = "文档";
                var point = PointIdFactory.id(UUID.fromString(((QdrantIdMappingVectorStore) store).toPointId(id)));
                var original = Points.PointStruct.newBuilder().setId(point)
                        .setVectors(VectorsFactory.vectors(new float[]{1, 0, 0, 0}))
                        .putPayload(NativeQdrantVectorStore.DEFAULT_CONTENT_FIELD_NAME, ValueFactory.value("原文"))
                        .putPayload("source", field.contains("[") ? ValueFactory.value(List.of(ValueFactory.value("other")))
                                : ValueFactory.value(Map.of("id", ValueFactory.value("other"))))
                        .putPayload("nebula_id", ValueFactory.value(id))
                        .putPayload(field, ValueFactory.value(id)).build();
                client.upsertAsync(collection, List.of(original)).get();
                assertThat(service.get(id).getContent()).isEqualTo("原文");
                when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
                assertThat(service.update(Document.simple(id, "改写"))).isTrue();
                assertThat(service.get(id).getContent()).isEqualTo("改写");
                service.add(Document.simple(id, "再次写入"));
                assertThat(service.delete(id)).isTrue();
                service.add(Document.simple(id, "新增"));
                service.deleteAll(List.of(id));
                assertThat(client.retrieveAsync(collection, point, true, true, null).get()).isEmpty();

                // 嵌套路径与请求一致，也不能替代缺失的顶层字段。
                var missing = original.toBuilder().removePayload(field)
                        .putPayload("source", field.contains("[") ? ValueFactory.value(List.of(ValueFactory.value(id)))
                                : ValueFactory.value(Map.of("id", ValueFactory.value(id)))).build();
                client.upsertAsync(collection, List.of(missing)).get();
                var before = client.retrieveAsync(collection, point, true, true, null).get();
                assertThatThrownBy(() -> service.delete(id)).isInstanceOf(VectorStoreException.class);
                assertThatThrownBy(() -> service.update(Document.simple(id, "覆盖"))).isInstanceOf(VectorStoreException.class);
                assertThat(client.retrieveAsync(collection, point, true, true, null).get()).isEqualTo(before);
            } finally {
                client.deleteCollectionAsync(collection).get();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @EnabledIfEnvironmentVariable(named = "NEBULA_TEST_QDRANT_PORT", matches = "[0-9]+")
    void conflictingPointInLastPagePreventsAllWritesAndDeletes(boolean mapped) throws Exception {
        int port = Integer.parseInt(System.getenv("NEBULA_TEST_QDRANT_PORT"));
        try (var client = new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", port, false).build())) {
            var store = QdrantVectorStoreFactory.create(client, model, collection, false,
                    mapped, "integration.nebula", "source_id");
            var service = service(store);
            service.createCollection(4);
            try {
                String shortId = "1-1-1-1-1";
                String id = mapped ? shortId : UUID.fromString(shortId).toString();
                String key = mapped ? ((QdrantIdMappingVectorStore) store).toPointId(id) : id;
                var point = PointIdFactory.id(UUID.fromString(key));
                when(model.embed(anyList(), any(), any())).thenReturn(List.of(new float[]{1, 0, 0, 0}));
                when(model.embed(anyString())).thenReturn(new float[]{1, 0, 0, 0});
                service.add(Document.simple(id, "原文"));
                assertThat(service.search("原文", 1).getDocumentIds()).containsExactly(id);
                if (!mapped) {
                    var original = client.retrieveAsync(collection, point, true, true, null).get();
                    assertThatThrownBy(() -> service.add(Document.simple(shortId, "改写"))).isInstanceOf(VectorStoreException.class);
                    assertThatThrownBy(() -> service.delete(shortId)).isInstanceOf(VectorStoreException.class);
                    var invalid = IntStream.rangeClosed(0, NativeVectorStore.PAGE_SIZE)
                            .mapToObj(i -> Document.simple(i == NativeVectorStore.PAGE_SIZE ? shortId : UUID.randomUUID().toString(), "正文"))
                            .toList();
                    clearInvocations(model);
                    assertThatThrownBy(() -> service.addAll(invalid)).isInstanceOf(VectorStoreException.class);
                    assertThatThrownBy(() -> service.deleteAll(invalid.stream().map(Document::getId).toList()))
                            .isInstanceOf(VectorStoreException.class);
                    verifyNoInteractions(model);
                    assertThat(service.count()).isOne();
                    assertThat(client.retrieveAsync(collection, point, true, true, null).get()).isEqualTo(original);
                }
                var conflict = Points.PointStruct.newBuilder().setId(point)
                        .setVectors(VectorsFactory.vectors(new float[]{1, 0, 0, 0}))
                        .putPayload(NativeQdrantVectorStore.DEFAULT_CONTENT_FIELD_NAME, ValueFactory.value("保留"))
                        .putPayload("source_id", ValueFactory.value("other"))
                        .putPayload("nebula_id", ValueFactory.value("other")).build();
                client.upsertAsync(collection, List.of(conflict)).get();
                var before = client.retrieveAsync(collection, point, true, true, null).get();
                assertThatThrownBy(() -> service.search("原文", 1)).hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.search("原文", 1, Map.of("nebula_id", "other")))
                        .hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.searchByVector(List.of(1d, 0d, 0d, 0d), 1)).hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.get(id)).hasMessageContaining("身份冲突");
                clearInvocations(model);
                var doc = Document.simple(id, "改写");
                var batch = IntStream.rangeClosed(0, NativeVectorStore.PAGE_SIZE)
                        .mapToObj(i -> i == NativeVectorStore.PAGE_SIZE ? doc : Document.simple(UUID.randomUUID().toString(), "正文"))
                        .toList();
                assertThatThrownBy(() -> service.add(doc)).hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.update(doc)).isInstanceOf(VectorStoreException.class);
                assertThatThrownBy(() -> service.upsert(doc)).hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.addAll(batch)).hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.delete(id)).hasMessageContaining("身份冲突");
                assertThatThrownBy(() -> service.deleteAll(batch.stream().map(Document::getId).toList()))
                        .hasMessageContaining("身份冲突");
                verifyNoInteractions(model);
                assertThat(service.count()).isOne();
                assertThat(client.retrieveAsync(collection, point, true, true, null).get()).isEqualTo(before);
            } finally {
                client.deleteCollectionAsync(collection).get();
            }
        }
    }
}
