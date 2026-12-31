package io.nebula.ai.spring.vectorstore;

import io.qdrant.client.ConditionFactory;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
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

    @Override
    public FilteredTarget select(Map<String, Object> filter) {
        var builder = Common.Filter.newBuilder();
        filter.forEach((key, value) -> {
            if (key.contains(".") || key.contains("[") || key.contains("]") || key.contains("\"")
                    || key.equals(DEFAULT_CONTENT_FIELD_NAME)) {
                throw new IllegalArgumentException("不支持的 Qdrant 元数据键: " + key);
            }
            // Qdrant 的普通匹配会命中包含目标值的数组，标量相等必须排除这类记录。
            builder.addMust(condition(key, value)).addMustNot(condition(key + "[]", value));
        });
        Common.Filter where = builder.build();
        // 按物理名执行，避免检查与删除之间别名切换导致误删新集合。
        String target = resolveTarget();
        return new FilteredTarget(
                () -> await(client.countAsync(target, where, true)),
                () -> {
                    var result = await(client.deleteAsync(target, where));
                    if (result.getStatus() != Points.UpdateStatus.Completed) {
                        throw new IllegalStateException("Qdrant 未确认完成: " + result.getStatus());
                    }
                },
                () -> {
                    if (!target.equals(resolveTarget())) {
                        throw new IllegalStateException("Qdrant 目标集合已切换: " + collection);
                    }
                });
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
