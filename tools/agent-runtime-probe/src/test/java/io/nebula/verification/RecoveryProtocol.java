package io.nebula.verification;

import com.networknt.schema.Schema;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 恢复只读视图/结果与事件的封闭传输契约；不是完整 AgentRunSnapshot。 */
public final class RecoveryProtocol {
    public static final int MAX_PAYLOAD_BYTES = 1_048_576;
    public static final int MAX_ENVELOPE_BYTES = 4_194_304;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40)
                    .maxStringLength(MAX_PAYLOAD_BYTES).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();
    private static final Map<String, Map<String, Object>> SCHEMAS = schemas();
    private static final Map<String, Schema> REGISTERED = compile();
    private RecoveryProtocol() { }

    public static Map<String, Map<String, Object>> schemas() {
        var key = object("taskDefinitionId", id(), "taskDefinitionVersion", id(), "catalogRevision", id(),
                "stateSchemaVersion", id(), "artifactSchemaVersion", id(), "projectionPolicyVersion", id());
        var view = object("schemaVersion", constant("1.0"), "runId", id(), "revision", position(RunEventChannel.MAX_REVISION, 0),
                "status", states(), "policy", key, "inputHash", Map.of("type", "string", "minLength", 64, "maxLength", 64),
                "stateJson", text(MAX_PAYLOAD_BYTES), "leaseUntil", date(), "runDeadline", date(), "observedAt", date(),
                "eventSequence", position(RunEventChannel.MAX_SEQUENCE, 0));
        optional(view, "artifactJson", text(MAX_PAYLOAD_BYTES)); optional(view, "reasonCode", id());
        var hint = object("schemaVersion", constant("1.0"), "runId", id(), "revision", position(RunEventChannel.MAX_REVISION, 0),
                "sequence", position(RunEventChannel.MAX_SEQUENCE, 1), "type", constant("HINT"), "code", id());
        var committed = object("schemaVersion", constant("1.0"), "runId", id(), "revision", position(RunEventChannel.MAX_REVISION, 1),
                "sequence", position(RunEventChannel.MAX_SEQUENCE, 1), "type", constant("SNAPSHOT_COMMITTED"),
                "status", states(), "snapshotRef", text(160));
        var result = object("outcome", enumeration("FINALIZED", "NOOP", "CONFLICT"), "runId", id(),
                "observedRevision", position(RunEventChannel.MAX_REVISION, 0));
        optional(result, "committed", view);
        result.put("allOf", List.of(Map.of("if", Map.of("properties", Map.of("outcome", constant("FINALIZED"))),
                "then", Map.of("required", List.of("committed")), "else", Map.of("not", Map.of("required", List.of("committed"))))));
        return Map.of("recoveryView", document(view), "recoveryResult", document(result),
                "event", document(new LinkedHashMap<>(Map.of("oneOf", List.of(hint, committed)))));
    }

    public static String write(Object value) {
        Object wire = value instanceof RunEventChannel.Event event ? event.wire() : value;
        JsonNode tree = JSON.valueToTree(wire); removeNullMembers(tree);
        String raw = tree.toString();
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_ENVELOPE_BYTES) throw new IllegalArgumentException("RECOVERY_ENVELOPE_LIMIT");
        if (value instanceof RunRecovery.View) read(raw, "recoveryView", RunRecovery.View.class);
        else if (value instanceof RunRecovery.Result) read(raw, "recoveryResult", RunRecovery.Result.class);
        else if (value instanceof RunEventChannel.Event) read(raw, "event", RunEventChannel.Event.class);
        else throw new IllegalArgumentException("UNSUPPORTED_RECOVERY_TYPE");
        return raw;
    }
    public static RunRecovery.View readView(String raw) { return read(raw, "recoveryView", RunRecovery.View.class); }
    public static RunRecovery.Result readResult(String raw) { return read(raw, "recoveryResult", RunRecovery.Result.class); }
    public static RunEventChannel.Event readEvent(String raw) { return read(raw, "event", RunEventChannel.Event.class); }
    private static <T> T read(String raw, String name, Class<T> type) {
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_ENVELOPE_BYTES) throw new IllegalArgumentException("RECOVERY_ENVELOPE_LIMIT");
        var tree = JSON.readTree(raw);
        if (!REGISTERED.get(name).validate(tree).isEmpty()) throw new IllegalArgumentException("RECOVERY_SCHEMA_INVALID");
        return JSON.treeToValue(tree, type);
    }
    static void jsonObject(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("RECOVERY_PAYLOAD_LIMIT");
        if (!JSON.readTree(raw).isObject()) throw new IllegalArgumentException("RECOVERY_OBJECT_REQUIRED");
    }
    private static Map<String, Schema> compile() {
        var result = new LinkedHashMap<String, Schema>();
        SCHEMAS.forEach((name, schema) -> result.put(name, SchemaRegistration.compile(JSON.writeValueAsString(schema))));
        return Map.copyOf(result);
    }
    private static void removeNullMembers(JsonNode node) {
        if (node.isObject()) {
            var names = node.properties().stream().filter(entry -> entry.getValue().isNull()).map(Map.Entry::getKey).toList();
            names.forEach(name -> ((ObjectNode) node).remove(name));
            node.properties().forEach(entry -> removeNullMembers(entry.getValue()));
        } else if (node.isArray()) node.forEach(RecoveryProtocol::removeNullMembers);
    }
    private static Map<String, Object> object(Object... fields) {
        var properties = new LinkedHashMap<String, Object>();
        for (int i = 0; i < fields.length; i += 2) properties.put((String) fields[i], fields[i + 1]);
        return new LinkedHashMap<>(Map.of("type", "object", "properties", properties,
                "required", List.copyOf(properties.keySet()), "additionalProperties", false));
    }
    @SuppressWarnings("unchecked") private static void optional(Map<String, Object> schema, String key, Object rule) {
        ((Map<String, Object>) schema.get("properties")).put(key, rule);
    }
    private static Map<String, Object> document(Map<String, Object> schema) {
        var result = new LinkedHashMap<>(schema); result.put("$schema", "https://json-schema.org/draft/2020-12/schema"); return result;
    }
    private static Object id() { return text(128); }
    private static Object text(int max) { return Map.of("type", "string", "minLength", 1, "maxLength", max); }
    private static Object date() { return Map.of("type", "string", "format", "date-time", "maxLength", 40); }
    private static Object constant(String value) { return Map.of("const", value); }
    private static Object position(long max, int min) { return Map.of("type", "integer", "minimum", min, "maximum", max); }
    private static Object states() { return enumeration("RUNNING", "CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED"); }
    private static Object enumeration(String... values) { return Map.of("enum", List.of(values)); }
}
