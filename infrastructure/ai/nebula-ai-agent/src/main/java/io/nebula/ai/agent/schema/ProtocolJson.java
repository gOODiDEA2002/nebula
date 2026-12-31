package io.nebula.ai.agent.schema;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 严格且精确保值的 JSON 边界；公共接口不暴露序列化库类型。 */
public final class ProtocolJson {
    public static final int MAX_PAYLOAD_BYTES = 1_048_576;
    public static final int MAX_ENVELOPE_BYTES = 4_194_304;
    private static final int MAX_PAYLOAD_NODES = 65_536;
    private static final int MAX_SNAPSHOT_NODES = 131_072;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40)
                    .maxStringLength(MAX_PAYLOAD_BYTES).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private ProtocolJson() { }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> immutableObject(Map<String, Object> value) {
        return immutableObject(value, MAX_PAYLOAD_BYTES, MAX_PAYLOAD_NODES);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> immutableObject(Map<String, Object> value, int maximumBytes, int maximumNodes) {
        if (value == null) throw invalid("OBJECT_REQUIRED");
        var frozen = (Map<String, Object>) freeze(value, 0, new int[2], maximumBytes, maximumNodes);
        if (JSON.writeValueAsString(frozen).getBytes(StandardCharsets.UTF_8).length > maximumBytes) throw invalid("BYTE_LIMIT");
        return frozen;
    }

    public static String write(Map<String, Object> value) {
        return JSON.writeValueAsString(immutableObject(value));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> readObject(String raw) {
        requireBytes(raw);
        try {
            JsonNode tree = JSON.readTree(raw);
            if (tree == null || !tree.isObject()) throw invalid("OBJECT_REQUIRED");
            return immutableObject(JSON.convertValue(tree, Map.class));
        } catch (tools.jackson.core.JacksonException malformed) {
            // 统一为公共参数错误；不泄漏 SDK 类型、原文片段或解析器生成的消息。
            throw invalid("INVALID_JSON");
        }
    }

    /** 对象键排序，数组保序，数值精确规范化；不宣称实现 RFC 8785。 */
    public static String fingerprint(Map<String, Object> value) {
        return fingerprint(value, MAX_PAYLOAD_BYTES);
    }

    public static String fingerprint(Map<String, Object> value, int maximumBytes) {
        return fingerprint(value, maximumBytes, MAX_PAYLOAD_NODES);
    }

    static String fingerprintSnapshot(Map<String, Object> value) {
        return fingerprint(value, MAX_ENVELOPE_BYTES, MAX_SNAPSHOT_NODES);
    }

    private static String fingerprint(Map<String, Object> value, int maximumBytes, int maximumNodes) {
        if (maximumBytes < 1 || maximumBytes > MAX_ENVELOPE_BYTES) throw invalid("BYTE_LIMIT");
        String canonical = canonical(JSON.valueToTree(immutableObject(value, maximumBytes, maximumNodes)));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Object freeze(Object value, int depth, int[] size, int maximumBytes, int maximumNodes) {
        if (depth > 32 || ++size[0] > maximumNodes) throw invalid("JSON_RESOURCE_LIMIT");
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof String text) {
            if (text.length() > MAX_PAYLOAD_BYTES || (size[1] += text.length()) > maximumBytes) {
                throw invalid("JSON_RESOURCE_LIMIT");
            }
            return text;
        }
        if (value instanceof Number number) return number(number);
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<String, Object>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key) || key.length() > 256) throw invalid("JSON_KEY");
                result.put((String) freeze(key, depth + 1, size, maximumBytes, maximumNodes), freeze(entry.getValue(), depth + 1, size, maximumBytes, maximumNodes));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> items) {
            var result = new ArrayList<>();
            for (var item : items) result.add(freeze(item, depth + 1, size, maximumBytes, maximumNodes));
            return Collections.unmodifiableList(result);
        }
        throw invalid("NON_JSON_VALUE");
    }

    private static BigDecimal number(Number number) {
        if (!(number instanceof Byte || number instanceof Short || number instanceof Integer
                || number instanceof Long || number instanceof Float || number instanceof Double
                || number instanceof BigInteger || number instanceof BigDecimal)) throw invalid("JSON_NUMBER");
        String raw = number.toString();
        if (raw.length() > 64) throw invalid("JSON_NUMBER");
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException error) {
            throw invalid("JSON_NUMBER");
        }
    }

    private static String canonical(JsonNode node) {
        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            node.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            return sorted.entrySet().stream()
                    .map(entry -> JSON.writeValueAsString(entry.getKey()) + ":" + canonical(entry.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
        }
        if (node.isArray()) {
            var items = new ArrayList<String>();
            node.forEach(item -> items.add(canonical(item)));
            return "[" + String.join(",", items) + "]";
        }
        return node.isNumber() ? node.decimalValue().stripTrailingZeros().toString() : node.toString();
    }

    private static void requireBytes(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            throw invalid("BYTE_LIMIT");
        }
    }

    private static IllegalArgumentException invalid(String code) {
        return new IllegalArgumentException("RUN_PROTOCOL_" + code);
    }
}
