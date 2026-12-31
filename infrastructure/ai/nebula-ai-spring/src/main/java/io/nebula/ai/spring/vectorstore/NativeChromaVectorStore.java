package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.exception.VectorStoreException;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaApi.QueryRequest.Include;
import org.springframework.ai.chroma.vectorstore.ChromaVectorStore;
import org.springframework.ai.embedding.EmbeddingModel;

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
            collectionId = resolveTarget();
            if (collectionId == null) {
                throw new IllegalStateException("Chroma 初始化后未找到集合: " + collection);
            }
        }
    }

    @Override
    public String collection() {
        return collection;
    }

    private String resolveTarget() {
        var target = api.getCollection(TENANT, DATABASE, collection);
        if (target == null) {
            return null;
        }
        if (!collection.equals(target.name()) || target.id() == null || target.id().isBlank()) {
            throw new IllegalStateException("未能定位 Chroma 集合: " + collection);
        }
        return target.id();
    }

    @Override
    public boolean collectionExists() {
        String actual = resolveTarget();
        if (actual == null) {
            return false;
        }
        if (collectionId != null && !actual.equals(collectionId)) {
            throw new IllegalStateException("Chroma 目标集合已切换: " + collection);
        }
        return true;
    }

    private void checkTarget() {
        if (collectionId == null || !collectionExists()) {
            throw new IllegalStateException("Chroma 集合不存在或未初始化: " + collection);
        }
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

    private static Map<String, Object> where(Map<String, Object> filter) {
        if (filter.isEmpty()) {
            return null;
        }
        var clauses = filter.entrySet().stream()
                .map(entry -> Map.<String, Object>of(entry.getKey(), Map.of("$eq", entry.getValue())))
                .toList();
        return clauses.size() == 1 ? clauses.getFirst() : Map.of("$and", clauses);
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
