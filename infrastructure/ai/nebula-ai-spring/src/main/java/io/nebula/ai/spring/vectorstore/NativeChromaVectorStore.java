package io.nebula.ai.spring.vectorstore;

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
    private static final int PAGE_SIZE = 512;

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
        }
    }

    @Override
    public String collection() {
        return collection;
    }

    private String resolveTarget() {
        var target = api.getCollection(TENANT, DATABASE, collection);
        if (target == null || target.id() == null || target.id().isBlank()) {
            throw new IllegalStateException("未能定位 Chroma 集合: " + collection);
        }
        return target.id();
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

    @Override
    public FilteredTarget select(Map<String, Object> filter) {
        var clauses = filter.entrySet().stream()
                .map(entry -> Map.<String, Object>of(entry.getKey(), Map.of("$eq", entry.getValue())))
                .toList();
        Map<String, Object> where = clauses.size() == 1 ? clauses.getFirst() : Map.of("$and", clauses);
        return new FilteredTarget(() -> count(where),
                () -> {
                    int status = api.deleteEmbeddings(TENANT, DATABASE, collectionId,
                            new ChromaApi.DeleteEmbeddingsRequest(null, where));
                    if (status < 200 || status >= 300) {
                        throw new IllegalStateException("Chroma 删除失败，HTTP " + status);
                    }
                },
                () -> {
                    if (!resolveTarget().equals(collectionId)) {
                        throw new IllegalStateException("Chroma 目标集合已切换: " + collection);
                    }
                });
    }

    private int count(Map<String, Object> where) {
        int offset = 0;
        Set<String> pageStarts = new HashSet<>();
        while (true) {
            var request = new ChromaApi.GetEmbeddingsRequest(null, where, PAGE_SIZE, offset, List.of());
            List<String> ids = api.getEmbeddings(TENANT, DATABASE, collectionId, request).ids();
            if (ids.isEmpty()) {
                return offset;
            }
            if (ids.size() > PAGE_SIZE || !pageStarts.add(ids.getFirst())
                    || ids.stream().anyMatch(id -> id == null || id.isBlank())
                    || new HashSet<>(ids).size() != ids.size()) {
                throw new IllegalStateException("Chroma 条件分页异常，已读取 " + offset);
            }
            offset = Math.addExact(offset, ids.size());
        }
    }
}
