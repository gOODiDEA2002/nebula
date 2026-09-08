package io.nebula.ai.agent.context;

import io.nebula.ai.agent.schema.ProtocolJson;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

/** 确定性必需输入/可省略明细投影。计量器必须包含消息、工具定义及模型输出预留。 */
public final class ContextProjector {
    private ContextProjector() { }
    public record Detail(String id, int priority, Map<String, Object> value) {
        public Detail {
            if (id == null || id.isBlank() || id.length() > 128 || priority < 0) throw new IllegalArgumentException("INVALID_CONTEXT_DETAIL");
            value = ProtocolJson.immutableObject(value);
        }
    }
    public record Result(Map<String, Object> value, List<String> omitted, long measured, String meterId) {
        public Result { value = ProtocolJson.immutableObject(value); omitted = List.copyOf(omitted); }
    }

    public static Result select(Map<String, Object> required, List<Detail> details, long limit,
                                String meterId, ToLongFunction<Map<String, Object>> meter) {
        if (limit < 1 || meterId == null || meterId.isBlank() || meterId.length() > 128 || meter == null)
            throw new IllegalArgumentException("INVALID_CONTEXT_BUDGET");
        required = ProtocolJson.immutableObject(required);
        details = List.copyOf(details);
        if (details.size() > 500 || details.stream().map(Detail::id).distinct().count() != details.size())
            throw new IllegalArgumentException("INVALID_CONTEXT_DETAILS");
        // 输入顺序作为同优先级的稳定次序，不引入 HashMap 遍历差异或模型摘要。
        var ordered = details.stream().sorted(Comparator.comparingInt(Detail::priority)).toList();
        var selected = new LinkedHashMap<String, Object>();
        var minimum = value(required, details, selected);
        if (measure(meter, minimum) > limit) throw new IllegalStateException("CONTEXT_LIMIT");
        for (Detail detail : ordered) {
            selected.put(detail.id(), detail.value());
            if (measure(meter, value(required, details, selected)) > limit) selected.remove(detail.id());
        }
        var result = value(required, details, selected);
        long measured = measure(meter, result);
        if (measured > limit) throw new IllegalStateException("CONTEXT_LIMIT");
        return new Result(result, omitted(details, selected.keySet()), measured, meterId);
    }
    private static long measure(ToLongFunction<Map<String, Object>> meter, Map<String, Object> value) {
        long measured = meter.applyAsLong(value);
        if (measured < 0) throw new IllegalArgumentException("INVALID_CONTEXT_MEASUREMENT");
        return measured;
    }
    private static Map<String, Object> value(Map<String, Object> required, List<Detail> details, Map<String, Object> selected) {
        var result = new LinkedHashMap<String, Object>();
        result.put("required", required); result.put("details", new LinkedHashMap<>(selected));
        result.put("projection", Map.of("version", "1.0", "omittedDetailRefs", omitted(details, selected.keySet())));
        return ProtocolJson.immutableObject(result);
    }
    private static List<String> omitted(List<Detail> details, Set<String> selected) {
        var result = new ArrayList<String>();
        details.forEach(detail -> { if (!selected.contains(detail.id())) result.add(detail.id()); });
        return List.copyOf(result);
    }
}
