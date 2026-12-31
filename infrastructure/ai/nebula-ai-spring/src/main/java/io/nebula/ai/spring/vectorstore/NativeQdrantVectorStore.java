package io.nebula.ai.spring.vectorstore;

import io.grpc.Status;
import io.nebula.ai.core.exception.VectorStoreException;
import io.qdrant.client.WithPayloadSelectorFactory;
import io.qdrant.client.WithVectorsSelectorFactory;
import io.qdrant.client.ConditionFactory;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QueryFactory;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.VectorsFactory;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Common;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.model.EmbeddingUtils;
import org.springframework.ai.observation.conventions.VectorStoreProvider;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;

import java.lang.reflect.Array;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.IntStream;

final class NativeQdrantVectorStore extends QdrantVectorStore implements NativeVectorStore {

    private final QdrantClient client;
    private final String collection;

    NativeQdrantVectorStore(QdrantClient client, EmbeddingModel model, String collection, boolean initialize) {
        super(QdrantVectorStore.builder(client, model).collectionName(collection)
                .contentFieldName(DEFAULT_CONTENT_FIELD_NAME).initializeSchema(initialize));
        this.client = client;
        this.collection = collection;
    }

    @Override
    public String collection() {
        return collection;
    }

    @Override
    public String nativeId(String id) {
        String canonical = UUID.fromString(id).toString();
        if (!canonical.equalsIgnoreCase(id)) {
            throw new IllegalArgumentException("Qdrant 原生 ID 必须为 UUID");
        }
        return canonical;
    }

    String verifiedId(String pointId, Map<String, Object> metadata) {
        if (!metadata.containsKey("nebula_id")) return pointId;
        if (metadata.get("nebula_id") instanceof String original) {
            if (pointId.equals(original)) return original;
            if (pointId.equalsIgnoreCase(original)) {
                nativeId(pointId);
                return original;
            }
        }
        throw new VectorStoreException("文档身份冲突: " + pointId + ", nebula_id");
    }

    // 父类在操作前查询模型维度，部分模型会为此发起一次嵌入，早于身份预检。
    @Override
    public VectorStoreObservationContext.Builder createObservationContextBuilder(String operation) {
        return VectorStoreObservationContext.builder(VectorStoreProvider.QDRANT.value(), operation)
                .collectionName(collection);
    }

    @Override
    public void doAdd(List<Document> documents) {
        prepareAdd(documents, null).accept(documents);
    }

    // 全批预检一次，分批和重试始终使用同一物理集合。
    Consumer<List<Document>> prepareAdd(List<Document> documents, QdrantIdMappingVectorStore mapping) {
        if (documents.isEmpty()) return ignored -> {};
        String target = checkDocuments(documents, mapping);
        return batch -> {
            checkTarget(target);
            var points = embed(batch);
            checkTarget(target);
            confirm(await(client.upsertAsync(target, points)));
            checkTarget(target);
        };
    }

    private String checkDocuments(List<Document> documents, QdrantIdMappingVectorStore mapping) {
        var requested = new LinkedHashMap<String, String>();
        var unique = new HashMap<String, Document>();
        for (Document document : documents) {
            String key = nativeId(document.getId());
            String id = mapping == null ? verifiedId(key, document.getMetadata())
                    : mapping.verifiedId(key, document.getMetadata());
            requested.put(key, id);
            var prior = unique.putIfAbsent(key, document);
            if (prior != null && (!Objects.equals(prior.getText(), document.getText())
                    || !encodeMap(prior.getMetadata()).equals(encodeMap(document.getMetadata())))) {
                throw new VectorStoreException("同一向量主键存在冲突写入: " + key);
            }
        }
        return preflight(requested, mapping);
    }

    @Override
    public void doDelete(List<String> ids) {
        deleteById(ids, null);
    }

    void deleteById(List<String> ids, QdrantIdMappingVectorStore mapping) {
        if (ids.isEmpty()) return;
        var requested = new LinkedHashMap<String, String>();
        for (String id : ids) {
            String key = mapping == null ? nativeId(id) : mapping.toPointId(id);
            String previous = requested.putIfAbsent(key, id);
            if (mapping != null && previous != null && !previous.equals(id)) {
                throw new VectorStoreException("多个业务 ID 指向同一向量主键: " + key);
            }
        }
        String target = preflight(requested, mapping);
        checkTarget(target);
        confirm(await(client.deleteAsync(target, pointIds(List.copyOf(requested.keySet())))));
        checkTarget(target);
    }

    private static List<Common.PointId> pointIds(List<String> keys) {
        return keys.stream().map(UUID::fromString).map(PointIdFactory::id).toList();
    }

    private static Points.WithPayloadSelector identitySelector(String field) {
        if ("nebula_id".equals(field)) {
            return WithPayloadSelectorFactory.include(List.of(field));
        }
        // include 解析 JSON 路径，写入时使用的却是完整顶层键。引用语法不支持转义。
        if (field.indexOf('"') >= 0 || field.indexOf('\\') >= 0) {
            return WithPayloadSelectorFactory.exclude(List.of(DEFAULT_CONTENT_FIELD_NAME));
        }
        String literal = field.matches("[a-zA-Z0-9_-]+") ? field : '"' + field + '"';
        return WithPayloadSelectorFactory.include(List.of("nebula_id", literal));
    }

    private String preflight(Map<String, String> requested, QdrantIdMappingVectorStore mapping) {
        String field = mapping == null ? "nebula_id" : mapping.getOriginalDocIdField();
        var selector = identitySelector(field);
        String target = resolveTarget();
        var keys = List.copyOf(requested.keySet());
        for (int i = 0; i < keys.size(); i += PAGE_SIZE) {
            var batch = keys.subList(i, Math.min(keys.size(), i + PAGE_SIZE));
            var pending = new HashSet<>(batch);
            var rows = await(client.retrieveAsync(target, pointIds(batch),
                    selector, WithVectorsSelectorFactory.enable(false), null));
            for (var row : rows) {
                String key = nativeId(row.getId().getUuid());
                if (!pending.remove(key)) {
                    throw new VectorStoreException("向量库返回了未请求或重复的主键: " + key);
                }
                var payload = row.getPayloadMap();
                var metadata = new HashMap<String, Object>();
                if (payload.containsKey(field)) metadata.put(field, unpack(payload.get(field)));
                if (payload.containsKey("nebula_id")) metadata.put("nebula_id", unpack(payload.get("nebula_id")));
                if (mapping == null) {
                    verifiedId(key, metadata);
                } else if (!requested.get(key).equals(mapping.verifiedId(key, metadata))) {
                    throw new VectorStoreException("文档身份冲突: " + key);
                }
            }
        }
        return target;
    }

    Replacement prepareReplacement(Document document, QdrantIdMappingVectorStore mapping) {
        var documents = List.of(document);
        String target = checkDocuments(documents, mapping);
        checkTarget(target);
        var point = embed(documents).getFirst();
        checkTarget(target);
        return new Replacement(target, point);
    }

    private List<Points.PointStruct> embed(List<Document> documents) {
        var vectors = embeddingModel.embed(documents, EmbeddingOptions.builder().build(), batchingStrategy);
        if (vectors.size() != documents.size()) {
            throw new IllegalArgumentException("Qdrant 向量数量与文档不符");
        }
        return IntStream.range(0, documents.size()).mapToObj(i -> point(documents.get(i), vectors.get(i))).toList();
    }

    private Points.PointStruct point(Document document, float[] vector) {
        if (vector.length == 0) throw new IllegalArgumentException("Qdrant 需要非空向量");
        var payload = encodeMap(document.getMetadata());
        payload.put(DEFAULT_CONTENT_FIELD_NAME, ValueFactory.value(Objects.requireNonNullElse(document.getText(), "")));
        var point = Points.PointStruct.newBuilder().setId(PointIdFactory.id(UUID.fromString(document.getId())))
                .putAllPayload(payload).setVectors(VectorsFactory.vectors(vector)).build();
        for (float value : point.getVectors().getVector().getDense().getDataList()) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("Qdrant 向量包含非有限值");
        }
        return point;
    }

    // Spring AI 2.0 的 QdrantValueFactory 为包内类。与 add 保持相同编码，特别是 Long 按字符串存储。
    private static Map<String, Value> encodeMap(Map<?, ?> values) {
        var result = new HashMap<String, Value>();
        values.forEach((key, value) -> result.put((String) key, encode(value)));
        return result;
    }

    private static Value encode(Object value) {
        return switch (value) {
            case null -> ValueFactory.nullValue();
            case String text -> ValueFactory.value(text);
            case Integer number -> ValueFactory.value(number.longValue());
            case Long number -> ValueFactory.value(number.toString());
            case Double number -> ValueFactory.value(number.doubleValue());
            case Float number -> ValueFactory.value(number.doubleValue());
            case Boolean flag -> ValueFactory.value(flag);
            case Map<?, ?> map -> ValueFactory.value(encodeMap(map));
            case List<?> list -> ValueFactory.list(list.stream().map(NativeQdrantVectorStore::encode).toList());
            default -> {
                if (!value.getClass().isArray()) {
                    throw new IllegalArgumentException("不支持的 Qdrant 元数据类型: " + value.getClass());
                }
                yield ValueFactory.list(IntStream.range(0, Array.getLength(value))
                        .mapToObj(i -> encode(Array.get(value, i))).toList());
            }
        };
    }

    final class Replacement {
        private final String target;
        private final Points.PointStruct point;

        private Replacement(String target, Points.PointStruct point) {
            this.target = target;
            this.point = point;
        }

        void write() {
            var result = await(client.upsertAsync(target, List.of(point)));
            var status = result == null ? Points.UpdateStatus.UnknownUpdateStatus : result.getStatus();
            if (status == Points.UpdateStatus.ClockRejected) {
                throw new IllegalStateException("Qdrant 拒绝更新: " + status);
            }
            if (status != Points.UpdateStatus.Completed) throw new UnconfirmedWrite(status);
            checkTarget(target);
        }

        boolean matches() {
            var rows = await(client.retrieveAsync(target, point.getId(), true, true, null));
            checkTarget(target);
            if (rows.size() != 1) return false;
            var actual = rows.getFirst();
            var vector = actual.getVectors().getVector();
            // 已检查提交分量均有限。稠密向量按 protobuf 完整比较，归一化造成的差异也不能用来确认。
            return point.getId().equals(actual.getId()) && point.getPayloadMap().equals(actual.getPayloadMap())
                    && vector.hasDense() && point.getVectors().getVector().getDense().equals(vector.getDense());
        }
    }

    static final class UnconfirmedWrite extends IllegalStateException {
        private UnconfirmedWrite(Points.UpdateStatus status) {
            super("Qdrant 未确认完成: " + status);
        }
    }

    @Override
    public List<Row> read(List<String> ids) {
        var points = pointIds(ids);
        return await(client.retrieveAsync(collection, points, null)).stream().map(point -> {
            Map<String, Object> payload = unpack(point.getPayloadMap());
            String text = (String) payload.remove(DEFAULT_CONTENT_FIELD_NAME);
            return new Row(point.getId().getUuid(), text, payload);
        }).toList();
    }

    private static Map<String, Object> unpack(Map<String, Value> values) {
        Map<String, Object> result = new HashMap<>();
        values.forEach((key, value) -> result.put(key, unpack(value)));
        return result;
    }

    private static Object unpack(Value value) {
        return switch (value.getKindCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INTEGER_VALUE -> value.getIntegerValue();
            case DOUBLE_VALUE -> value.getDoubleValue();
            case BOOL_VALUE -> value.getBoolValue();
            case LIST_VALUE -> value.getListValue().getValuesList().stream().map(NativeQdrantVectorStore::unpack).toList();
            case STRUCT_VALUE -> unpack(value.getStructValue().getFieldsMap());
            case NULL_VALUE -> null;
            case KIND_NOT_SET -> throw new IllegalStateException("Qdrant 返回未识别的字段类型");
        };
    }

    private static Common.Filter where(Map<String, Object> filter) {
        var builder = Common.Filter.newBuilder();
        filter.forEach((key, value) -> {
            if (key.contains(".") || key.contains("[") || key.contains("]") || key.contains("\"")
                    || key.equals(DEFAULT_CONTENT_FIELD_NAME)) {
                throw new IllegalArgumentException("不支持的 Qdrant 元数据键: " + key);
            }
            // Qdrant 的普通匹配会命中包含目标值的数组，标量相等必须排除这类记录。
            builder.addMust(condition(key, value)).addMustNot(condition(key + "[]", value));
        });
        return builder.build();
    }

    List<Document> searchText(SearchRequest request, Map<String, Object> filter) {
        var conditions = where(filter);
        var vector = embeddingModel.embed(request.getQuery());
        var query = Points.SearchPoints.newBuilder().setCollectionName(collection)
                .addAllVector(EmbeddingUtils.toList(vector)).setLimit(request.getTopK())
                .setScoreThreshold((float) request.getSimilarityThreshold()).setFilter(conditions)
                .setWithPayload(WithPayloadSelectorFactory.enable(true)).build();
        return await(client.searchAsync(query)).stream().map(point -> {
            var metadata = unpack(point.getPayloadMap());
            var text = (String) metadata.remove(DEFAULT_CONTENT_FIELD_NAME);
            metadata.put(DocumentMetadata.DISTANCE.value(), 1f - point.getScore());
            return Document.builder().id(point.getId().getUuid()).text(text).metadata(metadata)
                    .score((double) point.getScore()).build();
        }).toList();
    }

    @Override
    public List<Hit> search(float[] vector, int topK, Map<String, Object> filter) {
        var where = where(filter);
        String target = resolveTarget();
        verifyStructure(target, vector.length);
        var query = Points.QueryPoints.newBuilder().setCollectionName(target)
                .setQuery(QueryFactory.nearest(vector)).setLimit(topK).setFilter(where)
                .setWithPayload(Points.WithPayloadSelector.newBuilder().setEnable(true)).build();
        var points = await(client.queryAsync(query));
        checkTarget(target);
        return points.stream().map(point -> {
            var payload = unpack(point.getPayloadMap());
            var text = (String) payload.remove(DEFAULT_CONTENT_FIELD_NAME);
            var id = point.getId();
            String key = id.hasNum() ? Long.toUnsignedString(id.getNum()) : id.getUuid();
            return new Hit(new Row(key, text, payload), point.getScore());
        }).toList();
    }

    @Override
    public FilteredTarget select(Map<String, Object> filter) {
        var where = where(filter);
        // 按物理名执行，避免检查与删除之间别名切换导致误删新集合。
        String target = resolveTarget();
        return new FilteredTarget(() -> await(client.countAsync(target, where, true)),
                () -> confirm(await(client.deleteAsync(target, where))), () -> checkTarget(target));
    }

    private static void confirm(Points.UpdateResult result) {
        if (result.getStatus() != Points.UpdateStatus.Completed) {
            throw new IllegalStateException("Qdrant 未确认完成: " + result.getStatus());
        }
    }

    @Override
    public ClearTarget<Common.PointId> clearTarget(String reservedAlias) {
        var request = Points.ScrollPoints.newBuilder().setCollectionName(collection).setLimit(PAGE_SIZE)
                .setWithPayload(Points.WithPayloadSelector.newBuilder().setEnable(false))
                .setWithVectors(Points.WithVectorsSelector.newBuilder().setEnable(false)).build();
        return new ClearTarget<>(() -> checkPhysical(reservedAlias, true),
                () -> await(client.countAsync(collection, Common.Filter.getDefaultInstance(), true)),
                () -> await(client.scrollAsync(request)).getResultList().stream()
                        .map(Points.RetrievedPoint::getId).toList(),
                ids -> confirm(await(client.deleteAsync(collection, ids))));
    }

    @Override
    public boolean collectionExists() {
        String target = resolveTarget();
        boolean exists = await(client.collectionExistsAsync(target));
        checkTarget(target);
        if (!exists && !target.equals(collection)) {
            throw new IllegalStateException("Qdrant 别名指向不存在的集合: " + target);
        }
        return exists;
    }

    @Override
    public void createCollection(int dimension, String reservedAlias) {
        checkPhysical(reservedAlias, false);
        RuntimeException uncertain = null;
        if (!await(client.collectionExistsAsync(collection))) {
            var params = VectorParams.newBuilder().setSize(dimension).setDistance(Distance.Cosine).build();
            checkPhysical(reservedAlias, false);
            try {
                await(client.createCollectionAsync(collection, params));
            } catch (RuntimeException failure) {
                // 并发创建或回包丢失时只回读，不重试写入，也不覆盖已有集合。
                switch (Status.fromThrowable(failure).getCode()) {
                    case ALREADY_EXISTS, DEADLINE_EXCEEDED, CANCELLED, UNAVAILABLE, UNKNOWN -> uncertain = failure;
                    default -> throw failure;
                }
            }
        }
        try {
            verifyStructure(collection, dimension);
            checkPhysical(reservedAlias, false);
        } catch (RuntimeException failure) {
            if (uncertain != null && uncertain != failure) {
                failure.addSuppressed(uncertain);
            }
            throw failure;
        }
    }

    private void verifyStructure(String target, int dimension) {
        var params = await(client.getCollectionInfoAsync(target)).getConfig().getParams();
        var config = params.getVectorsConfig();
        var vector = config.getParams();
        if (!config.hasParams() || params.getSparseVectorsConfig().getMapCount() != 0
                || vector.hasMultivectorConfig() || vector.getDistance() != Distance.Cosine) {
            throw new IllegalStateException("仅支持 Qdrant 单一未命名稠密余弦向量: " + target);
        }
        if (vector.getSize() != dimension) {
            throw new IllegalStateException("Qdrant 集合维度 " + vector.getSize() + " 与请求维度 " + dimension + " 不符");
        }
    }

    private void checkPhysical(String reservedAlias, boolean clearing) {
        if (collection.isBlank() || collection.equals(reservedAlias)
                || await(client.listAliasesAsync()).stream().anyMatch(alias ->
                        collection.equals(alias.getAliasName())
                                || clearing && collection.equals(alias.getCollectionName()))) {
            throw new IllegalStateException("Qdrant 集合名称为空或存在别名冲突: " + collection);
        }
    }

    static final class TargetChanged extends IllegalStateException {
        TargetChanged(String collection) {
            super("Qdrant 目标集合已切换: " + collection);
        }
    }

    private void checkTarget(String target) {
        if (!target.equals(resolveTarget())) {
            throw new TargetChanged(collection);
        }
    }

    private String resolveTarget() {
        return await(client.listAliasesAsync()).stream()
                .filter(alias -> collection.equals(alias.getAliasName()))
                .map(alias -> alias.getCollectionName()).findFirst().orElse(collection);
    }

    private static Common.Condition condition(String key, Object value) {
        // Qdrant 会将路径和数组表达式解释为嵌套查询，不能当作普通元数据键。
        if (value instanceof String text) {
            return ConditionFactory.matchKeyword(key, text);
        }
        if (value instanceof Boolean flag) {
            return ConditionFactory.match(key, flag);
        }
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            return ConditionFactory.range(key, Common.Range.newBuilder().setGte(number).setLte(number).build());
        }
        return ConditionFactory.match(key, ((Number) value).longValue());
    }

    private static <T> T await(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Qdrant 响应时被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Qdrant 操作失败", e.getCause());
        }
    }
}
