package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.exception.VectorStoreException;
import org.springframework.ai.chroma.vectorstore.ChromaApi.QueryRequest.Include;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaVectorStore;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.vectorstore.SearchRequest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 与 Spring AI 写入共享同一个客户端和集合，保留 2.0 版本的租户和数据库默认值。 */
public final class NativeChromaVectorStore extends ChromaVectorStore implements NativeVectorStore {

    private static final String TENANT = "SpringAiTenant";
    private static final String DATABASE = "SpringAiDatabase";

    private final ChromaApi api;
    private final String collection;
    private String collectionId;

    public NativeChromaVectorStore(ChromaApi api, EmbeddingModel model, String collection, boolean initialize) {
        super(ChromaVectorStore.builder(api, model).tenantName(TENANT).databaseName(DATABASE)
                .collectionName(collection).initializeSchema(initialize));
        this.api = api;
        this.collection = collection;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        super.afterPropertiesSet();
        if (collectionId == null) {
            var target = resolveTarget();
            if (target == null) {
                throw new IllegalStateException("Chroma 初始化后未找到集合: " + collection);
            }
            collectionId = target.id();
        }
    }

    @Override
    public String collection() {
        return collection;
    }

    private ChromaApi.Collection resolveTarget() {
        var target = api.getCollection(TENANT, DATABASE, collection);
        if (target == null) {
            return null;
        }
        if (!collection.equals(target.name()) || target.id() == null || target.id().isBlank()) {
            throw new IllegalStateException("未能定位 Chroma 集合: " + collection);
        }
        if (collectionId != null && !target.id().equals(collectionId)) {
            throw new IllegalStateException("Chroma 目标集合已切换: " + collection);
        }
        return target;
    }

    @Override
    public boolean collectionExists() {
        return resolveTarget() != null;
    }

    private ChromaApi.Collection checkTarget() {
        var target = collectionId == null ? null : resolveTarget();
        if (target == null) {
            throw new IllegalStateException("Chroma 集合不存在或未初始化: " + collection);
        }
        return target;
    }

    @Override
    public void createCollection(int dimension, String reservedAlias) {
        throw new VectorStoreException("Chroma 在首次写入时确定维度，不支持按指定维度建集合");
    }

    @Override
    public List<Row> read(List<String> ids) {
        var request = new ChromaApi.GetEmbeddingsRequest(ids, null, ids.size(), 0,
                List.of(Include.DOCUMENTS, Include.METADATAS));
        var response = api.getEmbeddings(TENANT, DATABASE, collectionId, request);
        var result = new ArrayList<Row>(response.ids().size());
        for (int i = 0; i < response.ids().size(); i++) {
            var metadata = response.metadata() == null ? null : response.metadata().get(i);
            result.add(new Row(response.ids().get(i), response.documents().get(i),
                    metadata == null ? Map.of() : new HashMap<>(metadata)));
        }
        return result;
    }

    /** 仅供完整文档更新使用。调用方须串行化同一 ID 的更新。 */
    Replacement prepareReplacement(Document document) {
        checkTarget();
        String id = document.getId();
        List<Row> old = read(List.of(id));
        if (!old.isEmpty()) {
            Row row = old.getFirst();
            if (old.size() != 1 || !id.equals(row.id()) || !id.equals(row.metadata().getOrDefault("nebula_id", id))) {
                throw new VectorStoreException("Chroma 旧文档身份不符: " + id);
            }
        }
        var vectors = embeddingModel.embed(List.of(document), EmbeddingOptions.builder().build(), batchingStrategy);
        if (vectors.size() != 1 || vectors.getFirst().length == 0) {
            throw new VectorStoreException("Chroma 替换需要一个非空向量");
        }
        float[] vector = vectors.getFirst().clone();
        for (float value : vector) {
            if (!Float.isFinite(value)) throw new VectorStoreException("Chroma 向量包含非有限值");
        }
        var request = new ChromaApi.AddEmbeddingsRequest(id, vector, document.getMetadata(), document.getText());
        var metadata = request.metadata().getFirst();
        var expected = Map.copyOf(metadata);
        // Spring AI 2.0 构造请求时会把 null 转为字符串 "null"，必须在构造后补入删除标记。
        if (!old.isEmpty()) {
            for (String key : old.getFirst().metadata().keySet()) {
                metadata.putIfAbsent(key, null);
            }
        }
        checkTarget();
        return new Replacement(request, expected);
    }

    final class Replacement {
        private final ChromaApi.AddEmbeddingsRequest request;
        private final Map<String, Object> expected;
        private final float[] vector;

        private Replacement(ChromaApi.AddEmbeddingsRequest request, Map<String, Object> expected) {
            this.request = request;
            this.expected = expected;
            this.vector = request.embeddings().getFirst().clone();
        }

        void write() {
            api.upsertEmbeddings(TENANT, DATABASE, collectionId, request);
        }

        boolean matches(boolean acknowledged) {
            // GetEmbeddingResponse 将标量都读成字符串。用服务端有类型的条件核对值，另查是否有多余字段。
            var query = new ChromaApi.GetEmbeddingsRequest(request.ids(), where(expected), 1, 0,
                    List.of(Include.DOCUMENTS, Include.METADATAS, Include.EMBEDDINGS));
            var response = api.getEmbeddings(TENANT, DATABASE, collectionId, query);
            var metadata = checkTarget().metadata();
            boolean allowRounding = acknowledged && metadata != null && "cosine".equals(metadata.get("hnsw:space"));
            return request.ids().equals(response.ids()) && request.documents().equals(response.documents())
                    && response.metadata() != null && response.metadata().size() == 1
                    && response.metadata().getFirst().keySet().equals(expected.keySet())
                    && response.embeddings() != null && response.embeddings().size() == 1
                    && matchesVector(response.embeddings().getFirst(), allowRounding);
        }

        private boolean matchesVector(float[] stored, boolean allowRounding) {
            if (stored == null || stored.length != vector.length) return false;
            for (int i = 0; i < stored.length; i++) {
                float value = vector[i];
                if (Float.compare(stored[i], value) == 0) continue;
                // cosine 归一化往返实测最多相差两个相邻单精度值。通信异常时只接受精确匹配。
                if (!allowRounding || !Float.isFinite(stored[i])
                        || stored[i] < Math.nextDown(Math.nextDown(value))
                        || stored[i] > Math.nextUp(Math.nextUp(value))) return false;
            }
            return true;
        }
    }

    private static Map<String, Object> where(Map<String, Object> filter) {
        if (filter.isEmpty()) {
            return null;
        }
        var clauses = filter.entrySet().stream()
                .map(entry -> Map.<String, Object>of(entry.getKey(), Map.of("$eq", entry.getValue())))
                .toList();
        return clauses.size() == 1 ? clauses.getFirst() : Map.of("$and", clauses);
    }

    List<Document> searchText(SearchRequest request, Map<String, Object> filter) {
        var conditions = where(filter);
        var vector = embeddingModel.embed(request.getQuery());
        var query = new ChromaApi.QueryRequest(vector, request.getTopK(), conditions);
        var response = api.queryCollection(TENANT, DATABASE, collectionId, query);
        var documents = new ArrayList<Document>();
        for (var hit : api.toEmbeddingResponseList(response)) {
            // 与 Spring AI 2.0 一致，阈值按单精度比较，返回分数按双精度计算。
            float distance = hit.distances().floatValue();
            if (1f - distance >= request.getSimilarityThreshold()) {
                var metadata = hit.metadata() == null ? new HashMap<String, Object>() : new HashMap<>(hit.metadata());
                metadata.put(DocumentMetadata.DISTANCE.value(), distance);
                documents.add(Document.builder().id(hit.id()).text(hit.document()).metadata(metadata)
                        .score(1d - distance).build());
            }
        }
        return documents;
    }

    @Override
    public List<Hit> search(float[] vector, int topK, Map<String, Object> filter) {
        var request = new ChromaApi.QueryRequest(List.of(vector), topK, where(filter),
                List.of(Include.DOCUMENTS, Include.METADATAS, Include.DISTANCES));
        checkTarget();
        var response = api.queryCollection(TENANT, DATABASE, collectionId, request);
        checkTarget();
        var ids = response.ids().getFirst();
        var hits = new ArrayList<Hit>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            var metadata = response.metadata().getFirst().get(i);
            var row = new Row(ids.get(i), response.documents().getFirst().get(i),
                    metadata == null ? Map.of() : metadata);
            hits.add(new Hit(row, 1.0 - response.distances().getFirst().get(i)));
        }
        return hits;
    }

    @Override
    public FilteredTarget select(Map<String, Object> filter) {
        var where = where(filter);
        return new FilteredTarget(() -> where == null ? countAll() : countFiltered(where),
                () -> delete(new ChromaApi.DeleteEmbeddingsRequest(null, where)), this::checkTarget);
    }

    @Override
    public ClearTarget<String> clearTarget(String reservedAlias) {
        return new ClearTarget<>(this::checkTarget, this::countAll, () -> page(null, 0),
                ids -> delete(new ChromaApi.DeleteEmbeddingsRequest(ids, null)));
    }

    private void delete(ChromaApi.DeleteEmbeddingsRequest request) {
        int status = api.deleteEmbeddings(TENANT, DATABASE, collectionId, request);
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("Chroma 删除失败，HTTP " + status);
        }
    }

    private long countAll() {
        return api.countEmbeddings(TENANT, DATABASE, collectionId);
    }

    private List<String> page(Map<String, Object> where, int offset) {
        var request = new ChromaApi.GetEmbeddingsRequest(null, where, PAGE_SIZE, offset, List.of());
        var ids = api.getEmbeddings(TENANT, DATABASE, collectionId, request).ids();
        if (ids.size() > PAGE_SIZE || ids.stream().anyMatch(id -> id == null || id.isBlank())
                || new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalStateException("Chroma 条件分页异常，已读取 " + offset);
        }
        return ids;
    }

    private long countFiltered(Map<String, Object> where) {
        long offset = 0;
        Set<String> pageStarts = new HashSet<>();
        while (true) {
            checkTarget();
            if (offset > Integer.MAX_VALUE) {
                throw new IllegalStateException("Chroma 分页偏移量超出范围: " + offset);
            }
            List<String> ids = page(where, (int) offset);
            if (ids.isEmpty()) {
                return offset;
            }
            if (!pageStarts.add(ids.getFirst())) {
                throw new IllegalStateException("Chroma 条件分页异常，已读取 " + offset);
            }
            offset += ids.size();
        }
    }
}
