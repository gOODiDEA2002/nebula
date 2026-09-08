package io.nebula.verification;

import com.networknt.schema.Schema;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** F0 公共请求和完整持久快照；不包含模型会话或凭证，也不提供步骤续跑。 */
public final class RunProtocol {
    public static final int MAX_PAYLOAD_BYTES = 1_048_576;
    public static final int MAX_ENVELOPE_BYTES = 4_194_304;
    private static final Set<String> STATES = Set.of("CREATED", "RUNNING", "CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED");
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40)
                    .maxStringLength(MAX_PAYLOAD_BYTES).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Map<String, Schema> REGISTERED = compile();
    private RunProtocol() { }

    public record Request(String schemaVersion, String runId, String sessionId, String messageId,
                          String taskDefinitionId, String taskDefinitionVersion, Map<String, Object> input,
                          String inputHash, String previousSnapshotRef) {
        public Request {
            version(schemaVersion); ids(runId, sessionId, messageId, taskDefinitionId, taskDefinitionVersion);
            if (previousSnapshotRef != null) id(previousSnapshotRef);
            input = immutableJson(input);
            if (!hash(taskDefinitionId, taskDefinitionVersion, input, previousSnapshotRef).equals(inputHash)) {
                throw new IllegalArgumentException("INPUT_HASH_MISMATCH");
            }
        }
    }
    public record Budget(ExecutionBudget.Limits limits, ExecutionBudget.Deadlines deadlines,
                         ExecutionBudget.Snapshot counters, int proposalRepairs, int maxProposalRepairs) {
        public Budget {
            if (limits == null || deadlines == null || counters == null || maxProposalRepairs < 0
                    || proposalRepairs < 0 || proposalRepairs > maxProposalRepairs) throw invalid("BUDGET");
            var c = counters;
            if (c.models() < 0 || c.tools() < 0 || c.remote() < 0 || c.reservedModels() < 0 || c.reservedRemote() < 0
                    || c.chargedTokens() < 0 || c.reservedTokens() < 0 || c.estimatedAttempts() < 0
                    || c.estimatedAttempts() > c.models() || c.tools() > limits.tools()
                    || (long) c.models() + c.reservedModels() + (c.finalReserved() ? 1 : 0) > limits.models()
                    || (long) c.remote() + c.reservedRemote() > limits.remote()) throw invalid("BUDGET");
            if (c.stopReason() != null) id(c.stopReason());
            if (!"TOKEN_BOUND_VIOLATION".equals(c.stopReason())) {
                long available = limits.tokens() - c.chargedTokens();
                if (available < 0 || c.reservedTokens() > available
                        || (c.finalReserved() && limits.finalTokens() > available - c.reservedTokens())) throw invalid("BUDGET");
            }
        }
    }
    public record Entity(String namespace, String entityType, String entityId) {
        public Entity { ids(namespace, entityType, entityId); }
    }
    public record Artifact(String artifactId, String type, String schemaVersion, Map<String, Object> payload,
                           List<String> evidenceRefs, String completeness, String createdAt) {
        public Artifact {
            ids(artifactId, type, schemaVersion); payload = immutableJson(payload);
            evidenceRefs = uniqueIds(evidenceRefs, 2000);
            if (!Set.of("COMPLETE", "PARTIAL").contains(completeness)) throw invalid("ARTIFACT_COMPLETENESS");
            utc(createdAt);
        }
    }
    public record Snapshot(String schemaVersion, String runId, long revision, String status, Request request,
                           RunRecovery.PolicyKey policy, List<ToolCatalogSnapshot.Descriptor> catalog,
                           Budget budget, String phase, Map<String, Object> state, List<Artifact> artifacts,
                           List<Entity> entities, String leaseUntil, String runDeadline, long eventSequence,
                           String reasonCode) {
        public Snapshot {
            version(schemaVersion); ids(runId, phase);
            if (!STATES.contains(status) || revision < 0 || revision > RunEventChannel.MAX_REVISION
                    || eventSequence != revision * RunEventChannel.SEQUENCE_BLOCK
                    || status.equals("CREATED") && revision != 0) throw invalid("POSITION");
            if (request == null || policy == null || budget == null || !runId.equals(request.runId())
                    || !policy.taskDefinitionId().equals(request.taskDefinitionId())
                    || !policy.taskDefinitionVersion().equals(request.taskDefinitionVersion())) throw invalid("REQUEST_POLICY");
            catalog = List.copyOf(catalog); artifacts = List.copyOf(artifacts); entities = List.copyOf(entities);
            if (catalog.isEmpty() || catalog.size() > 128 || artifacts.size() > 128 || entities.size() > 2000) throw invalid("INDEX_LIMIT");
            uniqueIds(catalog.stream().map(ToolCatalogSnapshot.Descriptor::toolId).toList(), 128);
            uniqueIds(catalog.stream().map(ToolCatalogSnapshot.Descriptor::bindingId).toList(), 128);
            uniqueIds(catalog.stream().map(ToolCatalogSnapshot.Descriptor::wireName).toList(), 128);
            for (var tool : catalog) {
                if (!tool.catalogRevision().equals(policy.catalogRevision()) || !tool.projectionVersion().equals(policy.projectionPolicyVersion())) throw invalid("CATALOG_VERSION");
                SchemaRegistration.compile(JSON.writeValueAsString(tool.inputSchema()));
                SchemaRegistration.compile(JSON.writeValueAsString(tool.outputSchema()));
            }
            uniqueIds(artifacts.stream().map(Artifact::artifactId).toList(), 128);
            if (Set.copyOf(entities).size() != entities.size()) throw invalid("ENTITY_DUPLICATE");
            if (status.equals("PARTIAL") && artifacts.isEmpty()) throw invalid("ARTIFACT_REQUIRED");
            state = immutableJson(state); utc(leaseUntil); utc(runDeadline);
            if (reasonCode != null) id(reasonCode);
        }
    }

    public static String hash(String taskId, String taskVersion, Map<String, Object> input, String previous) {
        ids(taskId, taskVersion);
        var fields = new LinkedHashMap<String, Object>();
        fields.put("taskDefinitionId", taskId); fields.put("taskDefinitionVersion", taskVersion); fields.put("input", immutableJson(input));
        if (previous != null) { id(previous); fields.put("previousSnapshotRef", previous); }
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(JSON.valueToTree(fields)).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    public static String write(Object value) {
        if (!(value instanceof Request || value instanceof Snapshot)) throw invalid("TYPE");
        var tree = (ObjectNode) JSON.valueToTree(value);
        String name;
        if (value instanceof Request) { name = "runRequest"; omitNull(tree, "previousSnapshotRef"); }
        else if (value instanceof Snapshot) {
            name = "runSnapshot"; omitNull(tree, "reasonCode");
            omitNull((ObjectNode) tree.get("request"), "previousSnapshotRef");
            omitNull((ObjectNode) tree.at("/budget/counters"), "stopReason");
        } else throw invalid("TYPE");
        String raw = tree.toString(); validate(raw, name); return raw;
    }
    public static Request readRequest(String raw) { return JSON.treeToValue(validate(raw, "runRequest"), Request.class); }
    public static Snapshot readSnapshot(String raw) { return JSON.treeToValue(validate(raw, "runSnapshot"), Snapshot.class); }
    @SuppressWarnings("unchecked")
    public static Map<String, Object> readObject(String raw) {
        bytes(raw, MAX_PAYLOAD_BYTES); return immutableJson(JSON.convertValue(JSON.readTree(raw), Map.class));
    }
    public static String json(Map<String, Object> value) { return JSON.writeValueAsString(immutableJson(value)); }
    public static boolean sameJson(String left, String right) {
        bytes(left, MAX_ENVELOPE_BYTES); bytes(right, MAX_ENVELOPE_BYTES);
        return canonical(JSON.readTree(left)).equals(canonical(JSON.readTree(right)));
    }
    private static JsonNode validate(String raw, String name) {
        bytes(raw, MAX_ENVELOPE_BYTES);
        var tree = JSON.readTree(raw);
        if (!REGISTERED.get(name).validate(tree).isEmpty()) throw invalid("SCHEMA");
        return tree;
    }
    private static void omitNull(ObjectNode node, String name) { if (node.path(name).isNull()) node.remove(name); }

    // 公共协议共用同一严格编解码器；这些方法只在框架内部可见，不进入应用 API。
    static ObjectNode valueTree(Object value) { return (ObjectNode) JSON.valueToTree(value); }
    static JsonNode readTree(String raw, int max) { bytes(raw, max); return JSON.readTree(raw); }
    static <T> T decode(JsonNode tree, Class<T> type) { return JSON.treeToValue(tree, type); }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> immutableJson(Map<String, Object> value) {
        if (value == null) throw invalid("OBJECT_REQUIRED");
        var frozen = (Map<String, Object>) freeze(value, 0, new int[2]);
        bytes(JSON.writeValueAsString(frozen), MAX_PAYLOAD_BYTES); return frozen;
    }
    private static Object freeze(Object value, int depth, int[] size) {
        if (depth > 32 || ++size[0] > 65536) throw invalid("JSON_RESOURCE_LIMIT");
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof String text) {
            if (text.length() > MAX_PAYLOAD_BYTES || (size[1] += text.length()) > MAX_PAYLOAD_BYTES) throw invalid("JSON_RESOURCE_LIMIT");
            return text;
        }
        if (value instanceof Number number) {
            if (!(number instanceof Byte || number instanceof Short || number instanceof Integer || number instanceof Long
                    || number instanceof Float || number instanceof Double || number instanceof java.math.BigInteger || number instanceof BigDecimal)) throw invalid("JSON_NUMBER");
            String raw = number.toString(); if (raw.length() > 64) throw invalid("JSON_NUMBER");
            try { return new BigDecimal(raw); } catch (NumberFormatException error) { throw invalid("JSON_NUMBER"); }
        }
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<String, Object>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key) || key.length() > 256) throw invalid("JSON_KEY");
                result.put((String) freeze(key, depth + 1, size), freeze(entry.getValue(), depth + 1, size));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> items) {
            var result = new ArrayList<>(); for (var item : items) result.add(freeze(item, depth + 1, size));
            return Collections.unmodifiableList(result);
        }
        throw invalid("NON_JSON_VALUE");
    }
    private static String canonical(JsonNode node) {
        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>(); node.properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
            return sorted.entrySet().stream().map(e -> JSON.writeValueAsString(e.getKey()) + ":" + canonical(e.getValue()))
                    .collect(java.util.stream.Collectors.joining(",", "{", "}"));
        }
        if (node.isArray()) { var items = new ArrayList<String>(); node.forEach(n -> items.add(canonical(n))); return "[" + String.join(",", items) + "]"; }
        return node.isNumber() ? node.decimalValue().stripTrailingZeros().toString() : node.toString();
    }
    static List<String> uniqueIds(List<String> values, int max) {
        values = List.copyOf(values); values.forEach(RunProtocol::id);
        if (values.size() > max || Set.copyOf(values).size() != values.size()) throw invalid("DUPLICATE_OR_LIMIT"); return values;
    }
    static void bytes(String value, int max) { if (value == null || value.getBytes(StandardCharsets.UTF_8).length > max) throw invalid("BYTE_LIMIT"); }
    static void version(String value) { if (!"1.0".equals(value)) throw invalid("VERSION"); }
    static void ids(String... values) { for (String value : values) id(value); }
    static void id(String value) { if (value == null || value.isBlank() || value.length() > 128) throw invalid("ID"); }
    private static void utc(String value) { if (value == null || !value.endsWith("Z")) throw invalid("UTC"); Instant.parse(value); }
    private static IllegalArgumentException invalid(String part) { return new IllegalArgumentException("RUN_PROTOCOL_" + part); }

    public static Map<String, Map<String, Object>> schemas() { return RunProtocolSchemas.schemas(); }
    private static Map<String, Schema> compile() {
        var result = new LinkedHashMap<String, Schema>(); schemas().forEach((name, schema) -> result.put(name, SchemaRegistration.compile(JSON.writeValueAsString(schema))));
        return Map.copyOf(result);
    }
}
