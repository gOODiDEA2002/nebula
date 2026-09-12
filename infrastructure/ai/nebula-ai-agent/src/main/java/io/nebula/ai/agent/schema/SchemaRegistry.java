package io.nebula.ai.agent.schema;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 受限 Draft 2020-12 登记入口；公开接口仅使用 JDK 值类型。 */
public final class SchemaRegistry {
    public static final int MAX_SCHEMA_BYTES = 65_536;
    public static final int MAX_SCHEMA_NODES = 512;
    public static final int MAX_EXPANDED_NODES = 4_096;
    public static final int MAX_DOCUMENT_BYTES = 4_194_304;

    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40)
                    .maxStringLength(MAX_DOCUMENT_BYTES).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    public record Metrics(int bytes, int nodes, int expandedNodes) { }

    /** 不包含输入值或库生成的原始错误正文。 */
    public record Violation(String keyword, String instanceLocation) { }

    private SchemaRegistry() { }

    public static CompiledSchema compile(Map<String, Object> definition) {
        return compile(ProtocolJson.write(definition));
    }

    public static CompiledSchema compile(String definition) {
        var registered = NetworkntSchemaCompiler.register(definition);
        var metrics = registered.metrics();
        return new CompiledSchema(registered.schema(),
                new Metrics(metrics.bytes(), metrics.nodes(), metrics.expandedNodes()));
    }

    public static final class CompiledSchema {
        private final Schema schema;
        private final Metrics metrics;

        private CompiledSchema(Schema schema, Metrics metrics) {
            this.schema = schema;
            this.metrics = metrics;
        }

        public Metrics metrics() { return metrics; }

        /** 首个不满足的规则即停止；无效 JSON 和资源超限不伪装成普通规则不匹配。 */
        public List<Violation> validate(String document) {
            JsonNode node = parseDocument(document);
            try {
                return violations(schema.validate(node));
            } catch (SchemaException failure) {
                if (failure.getErrors() == null || failure.getErrors().isEmpty()) {
                    throw new IllegalStateException("SCHEMA_ENGINE_FAILURE");
                }
                return violations(failure.getErrors());
            }
        }

        public List<Violation> validate(Map<String, Object> document) {
            return validate(ProtocolJson.write(document));
        }

        public void requireValid(String document) {
            if (!validate(document).isEmpty()) throw new IllegalArgumentException("SCHEMA_VALIDATION_FAILED");
        }

        public void requireValid(Map<String, Object> document) {
            requireValid(ProtocolJson.write(document));
        }

        private static List<Violation> violations(List<com.networknt.schema.Error> errors) {
            return errors.stream().limit(1)
                    .map(error -> {
                        String path = error.getInstanceLocation().toString();
                        // required 的 instanceLocation 指向父对象；属性名来自登记 Schema，不读取输入值。
                        if ("required".equals(error.getKeyword()) && error.getProperty() != null) {
                            path += "/" + error.getProperty().replace("~", "~0").replace("/", "~1");
                        }
                        return new Violation(error.getKeyword(), path);
                    })
                    .toList();
        }
    }

    private static JsonNode parseDocument(String document) {
        if (document == null || document.getBytes(StandardCharsets.UTF_8).length > MAX_DOCUMENT_BYTES) {
            throw new IllegalArgumentException("JSON_BYTE_LIMIT");
        }
        final JsonNode node;
        try {
            node = JSON.readTree(document);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("JSON_INVALID");
        }
        if (node == null || node.isMissingNode()) throw new IllegalArgumentException("JSON_INVALID");
        requireShape(node, 0, new int[1]);
        return node;
    }

    private static void requireShape(JsonNode node, int depth, int[] count) {
        if (depth > 32 || ++count[0] > 65_536) throw new IllegalArgumentException("JSON_RESOURCE_LIMIT");
        if (node.isObject()) {
            node.properties().forEach(entry -> {
                if (entry.getKey().length() > 256) throw new IllegalArgumentException("JSON_KEY_LIMIT");
                requireShape(entry.getValue(), depth + 1, count);
            });
        } else if (node.isArray()) {
            node.forEach(child -> requireShape(child, depth + 1, count));
        }
    }
}
