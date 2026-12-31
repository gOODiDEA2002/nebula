package io.nebula.ai.spring.vectorstore;

import io.grpc.Status;
import io.qdrant.client.ConditionFactory;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QueryFactory;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Common;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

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

    @Override
    public List<Row> read(List<String> ids) {
        var points = ids.stream().map(UUID::fromString).map(PointIdFactory::id).toList();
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

    private void checkTarget(String target) {
        if (!target.equals(resolveTarget())) {
            throw new IllegalStateException("Qdrant 目标集合已切换: " + collection);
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
