package io.nebula.ai.rag.evidence;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 受控材料内部值边界；不把 Jackson 暴露为公共签名，不接受任意对象序列化。 */
final class EvidenceValues {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private EvidenceValues() { }

    static void identifier(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("INVALID_IDENTIFIER");
        }
    }

    static void text(String value, int limit, boolean emptyAllowed) {
        if (value == null || value.length() > limit || (!emptyAllowed && value.isBlank())) {
            throw new IllegalArgumentException("INVALID_SOURCE_RESULT");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw new IllegalArgumentException("INVALID_SOURCE_RESULT");
                }
            } else if (Character.isLowSurrogate(ch)) throw new IllegalArgumentException("INVALID_SOURCE_RESULT");
        }
    }

    static int bytes(Object value) { return JSON.writeValueAsBytes(value).length; }

    @SuppressWarnings("unchecked")
    static Map<String, Object> freezeMetadata(Map<String, Object> metadata) {
        if (metadata == null) return Map.of();
        return (Map<String, Object>) freeze(metadata, 0, new int[2]);
    }

    private static Object freeze(Object value, int depth, int[] used) {
        if (depth > 32 || ++used[0] > 4_096) throw new IllegalArgumentException("RESULT_LIMIT");
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof String text) {
            text(text, 1_048_576, true);
            used[1] += text.length();
            if (used[1] > 1_048_576) throw new IllegalArgumentException("RESULT_LIMIT");
            return text;
        }
        if (value instanceof BigDecimal number) {
            if (number.precision() > 1_000 || Math.abs((long) number.scale()) > 1_000) {
                throw new IllegalArgumentException("RESULT_LIMIT");
            }
            return number;
        }
        if (value instanceof BigInteger number) {
            if (number.bitLength() > 4_096) throw new IllegalArgumentException("RESULT_LIMIT");
            return number;
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Double decimal && Double.isFinite(decimal)
                || value instanceof Float floating && Float.isFinite(floating)) return value;
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<String, Object>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("INVALID_SOURCE_RESULT");
                freeze(key, depth + 1, used);
                copy.put(key, freeze(entry.getValue(), depth + 1, used));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            var copy = new ArrayList<>();
            for (Object item : list) copy.add(freeze(item, depth + 1, used));
            return Collections.unmodifiableList(copy);
        }
        throw new IllegalArgumentException("INVALID_SOURCE_RESULT");
    }
}
