package io.nebula.ai.agent.schema;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialects;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 内部编译器：先校验资源及支持能力，再用元 Schema 检查规则。 */
final class NetworkntSchemaCompiler {
    static final int MAX_SCHEMA_NODES = 512;
    static final int MAX_EXPANDED_NODES = 4096;
    private static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
    private static final ObjectMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                    .maxStringLength(16384).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(tools.jackson.databind.cfg.JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Set<String> ALLOWED = Set.of("$schema", "$defs", "$ref", "type", "properties",
            "required", "additionalProperties", "items", "minItems", "maxItems", "uniqueItems", "minLength",
            "maxLength", "enum", "const", "oneOf", "anyOf", "allOf", "not", "if", "then", "else",
            "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "format", "description", "pattern");

    private static final Schema META_SCHEMA = registry().getSchema(SchemaLocation.of(DIALECT));
    record Metrics(int bytes, int nodes, int expandedNodes) { }
    record Registration(Schema schema, Metrics metrics) { }

    private NetworkntSchemaCompiler() { }

    static JsonNode parse(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > 65536) throw new IllegalArgumentException("JSON_BYTE_LIMIT");
        return MAPPER.readTree(raw);
    }

    static Schema compile(String raw) { return register(raw).schema(); }

    static Registration register(String raw) {
        JsonNode node = parse(raw);
        if (node == null || node.isMissingNode()) throw new IllegalArgumentException("SCHEMA_OBJECT_REQUIRED");
        Map<String, List<String>> graph = new LinkedHashMap<>();
        preflight(node, "", graph);
        int expanded = expandedSize("", graph, new HashSet<>(), new HashMap<>());
        if (!META_SCHEMA.validate(node).isEmpty()) throw new IllegalArgumentException("SCHEMA_META_INVALID");
        return new Registration(registry(true).getSchema(node),
                new Metrics(raw.getBytes(StandardCharsets.UTF_8).length, graph.size(), expanded));
    }

    private static SchemaRegistry registry() { return registry(false); }

    private static SchemaRegistry registry(boolean failFast) {
        return SchemaRegistry.withDialect(Dialects.getDraft202012(), builder -> builder
                .schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).failFast(failFast).build())
                .resourceLoaders(loaders -> loaders.values(values -> {
                    values.clear();
                    values.add(iri -> { throw new IllegalArgumentException("SCHEMA_RESOURCE_DENIED"); });
                })));
    }

    /** 只验证可执行格式的上界；实际匹配仍交给已锁版 networknt，不自建正则引擎。 */
    private static void validateBoundedPattern(JsonNode node, JsonNode value) {
        if (!value.isString()) throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
        String pattern = value.asString();
        if (pattern.length() > 128 || !pattern.startsWith("^") || !pattern.endsWith("$")) {
            throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
        }
        int end = characterClassEnd(pattern, 1);
        int maximum = 1;
        if (end != pattern.length() - 1) {
            end = characterClassEnd(pattern, end);
            if (end >= pattern.length() - 1 || pattern.charAt(end) != '{'
                    || pattern.charAt(pattern.length() - 2) != '}') throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
            String[] range = pattern.substring(end + 1, pattern.length() - 2).split(",", -1);
            if (range.length != 2) throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
            int min = boundedCount(range[0]); int max = boundedCount(range[1]);
            if (min > max || max > 255) throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
            maximum += max;
        }
        JsonNode maxLength = node.get("maxLength");
        if (!node.path("type").asString("").equals("string") || maxLength == null || !maxLength.isIntegralNumber()
                || !maxLength.canConvertToInt() || maxLength.asInt() < 1 || maxLength.asInt() > maximum) {
            throw new IllegalArgumentException("PATTERN_LENGTH_REQUIRED");
        }
    }

    private static int boundedCount(String text) {
        if (text.isEmpty() || text.length() > 3 || text.length() > 1 && text.charAt(0) == '0'
                || !text.chars().allMatch(ch -> ch >= '0' && ch <= '9')) throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
        return Integer.parseInt(text);
    }

    private static int characterClassEnd(String pattern, int start) {
        if (start >= pattern.length() || pattern.charAt(start) != '[') throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
        int close = pattern.indexOf(']', start + 1);
        if (close <= start + 1) throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
        for (int i = start + 1; i < close; i++) {
            char first = pattern.charAt(i);
            if (first == '-' && i == close - 1) continue;
            if (first != '_' && characterKind(first) == 0) throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
            if (i + 2 < close && pattern.charAt(i + 1) == '-') {
                char last = pattern.charAt(i + 2);
                if (characterKind(first) == 0 || characterKind(first) != characterKind(last) || first > last) {
                    throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_PATTERN");
                }
                i += 2;
            }
        }
        return close + 1;
    }

    private static int characterKind(char value) {
        if (value >= 'a' && value <= 'z') return 1;
        if (value >= 'A' && value <= 'Z') return 2;
        if (value >= '0' && value <= '9') return 3;
        return 0;
    }

    private static void preflight(JsonNode node, String path, Map<String, List<String>> graph) {
        List<String> children = new ArrayList<>();
        graph.put(path, children);
        if (graph.size() > MAX_SCHEMA_NODES) {
            throw new IllegalArgumentException("SCHEMA_NODE_LIMIT");
        }
        if (node.isBoolean()) {
            return;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("SCHEMA_OBJECT_REQUIRED");
        }
        node.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (!ALLOWED.contains(key)) {
                throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_KEYWORD:" + key);
            }
            if ("$schema".equals(key) && (!value.isString() || !DIALECT.equals(value.asString()))) {
                throw new IllegalArgumentException("UNSUPPORTED_DIALECT");
            }
            if ("$ref".equals(key)) {
                if (!value.isString() || !value.asString().startsWith("#/$defs/")) {
                    throw new IllegalArgumentException("EXTERNAL_SCHEMA_REF");
                }
                String reference = value.asString();
                if (reference.indexOf('%') >= 0 || !canonicalPointerEscapes(reference)) {
                    throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_REF_ENCODING");
                }
                children.add(value.asString().substring(1));
            }
            if ("pattern".equals(key)) validateBoundedPattern(node, value);
            if ("format".equals(key) && (!value.isString() || !"date-time".equals(value.asString()))) {
                throw new IllegalArgumentException("UNSUPPORTED_SCHEMA_FORMAT");
            }
            switch (key) {
                case "properties", "$defs" -> {
                    if (!value.isObject()) {
                        throw new IllegalArgumentException("SCHEMA_MAP_REQUIRED");
                    }
                    value.properties().forEach(child -> addChild(child.getValue(),
                            path + "/" + key + "/" + pointerToken(child.getKey()), graph, children));
                }
                case "oneOf", "anyOf", "allOf" -> {
                    if (!value.isArray() || value.isEmpty()) {
                        throw new IllegalArgumentException("SCHEMA_ARRAY_REQUIRED");
                    }
                    for (int i = 0; i < value.size(); i++) {
                        addChild(value.get(i), path + "/" + key + "/" + i, graph, children);
                    }
                }
                case "items", "additionalProperties", "not", "if", "then", "else" ->
                        addChild(value, path + "/" + key, graph, children);
                default -> { }
            }
        });
    }

    private static void addChild(JsonNode node, String path, Map<String, List<String>> graph,
            List<String> children) {
        children.add(path);
        preflight(node, path, graph);
    }

    private static String pointerToken(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    private static boolean canonicalPointerEscapes(String reference) {
        for (int i = 0; i < reference.length(); i++) {
            if (reference.charAt(i) == '~') {
                if (++i == reference.length() || reference.charAt(i) != '0' && reference.charAt(i) != '1') return false;
            }
        }
        return true;
    }

    private static int expandedSize(String path, Map<String, List<String>> graph,
            Set<String> visiting, Map<String, Integer> sizes) {
        if (!graph.containsKey(path)) {
            throw new IllegalArgumentException("SCHEMA_REF_TARGET");
        }
        if (sizes.containsKey(path)) {
            return sizes.get(path);
        }
        if (!visiting.add(path)) {
            throw new IllegalArgumentException("SCHEMA_REF_CYCLE");
        }
        int size = 1;
        for (String child : graph.get(path)) {
            size += expandedSize(child, graph, visiting, sizes);
            if (size > MAX_EXPANDED_NODES) {
                throw new IllegalArgumentException("SCHEMA_EXPANSION_LIMIT");
            }
        }
        visiting.remove(path);
        sizes.put(path, size);
        return size;
    }
}
