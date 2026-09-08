package io.nebula.verification;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 请求与快照的外壳封闭；input/state/artifact payload 由对应版本的应用 Schema 二次校验。 */
final class RunProtocolSchemas {
    private RunProtocolSchemas() { }
    static Map<String, Map<String, Object>> schemas() {
        var request = object("schemaVersion", constant("1.0"), "runId", id(), "sessionId", id(), "messageId", id(),
                "taskDefinitionId", id(), "taskDefinitionVersion", id(), "input", jsonObject(),
                "inputHash", Map.of("type", "string", "minLength", 64, "maxLength", 64));
        optional(request, "previousSnapshotRef", id());
        var policy = object("taskDefinitionId", id(), "taskDefinitionVersion", id(), "catalogRevision", id(),
                "stateSchemaVersion", id(), "artifactSchemaVersion", id(), "projectionPolicyVersion", id());
        var tool = object("toolId", id(), "bindingId", id(), "wireName", id(), "catalogRevision", id(), "readOnly", constant(true),
                "requiredScopes", array(id(), 128), "dataClass", enumeration("PUBLIC", "DELEGATED", "INTERNAL", "SECRET"),
                "projectionVersion", id(), "inputSchema", jsonObject(), "outputSchema", jsonObject(), "bindingMetadata", jsonObject());
        var limits = object("models", number(Integer.MAX_VALUE, 1), "tools", count(), "remote", count(), "tokens", longCount(1), "finalTokens", longCount(1));
        var deadlines = object("execution", longCount(0), "finalization", longCount(1), "commit", longCount(1), "minimumStart", longCount(1));
        var counters = object("models", count(), "tools", count(), "remote", count(), "reservedModels", count(), "reservedRemote", count(),
                "chargedTokens", longCount(0), "reservedTokens", longCount(0), "finalReserved", Map.of("type", "boolean"), "estimatedAttempts", count());
        optional(counters, "stopReason", id());
        var budget = object("limits", limits, "deadlines", deadlines, "counters", counters, "proposalRepairs", count(), "maxProposalRepairs", count());
        var artifact = artifact();
        var entity = object("namespace", id(), "entityType", id(), "entityId", id());
        var snapshot = object("schemaVersion", constant("1.0"), "runId", id(), "revision", number(RunEventChannel.MAX_REVISION, 0),
                "status", enumeration("CREATED", "RUNNING", "CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED"),
                "request", request, "policy", policy, "catalog", array(tool, 128), "budget", budget, "phase", id(), "state", jsonObject(),
                "artifacts", array(artifact, 128), "entities", array(entity, 2000), "leaseUntil", date(), "runDeadline", date(),
                "eventSequence", number(RunEventChannel.MAX_SEQUENCE, 0));
        optional(snapshot, "reasonCode", id());
        return Map.of("runRequest", document(request), "runSnapshot", document(snapshot));
    }
    static Map<String, Object> artifact() {
        return object("artifactId", id(), "type", id(), "schemaVersion", id(), "payload", jsonObject(),
                "evidenceRefs", array(id(), 2000), "completeness", enumeration("COMPLETE", "PARTIAL"), "createdAt", date());
    }
    static Map<String, Object> object(Object... fields) {
        var props = new LinkedHashMap<String, Object>(); for (int i = 0; i < fields.length; i += 2) props.put((String) fields[i], fields[i + 1]);
        return new LinkedHashMap<>(Map.of("type", "object", "properties", props, "required", List.copyOf(props.keySet()), "additionalProperties", false));
    }
    @SuppressWarnings("unchecked") static void optional(Map<String, Object> schema, String field, Object rule) { ((Map<String, Object>) schema.get("properties")).put(field, rule); }
    static Map<String, Object> document(Map<String, Object> rule) { var result = new LinkedHashMap<>(rule); result.put("$schema", "https://json-schema.org/draft/2020-12/schema"); return result; }
    static Object id() { return Map.of("type", "string", "minLength", 1, "maxLength", 128); }
    static Object jsonObject() { return Map.of("type", "object"); }
    static Object count() { return number(Integer.MAX_VALUE, 0); }
    static Object longCount(int min) { return number(Long.MAX_VALUE, min); }
    static Object number(long max, int min) { return Map.of("type", "integer", "minimum", min, "maximum", max); }
    static Object constant(Object value) { return Map.of("const", value); }
    static Object enumeration(String... values) { return Map.of("enum", List.of(values)); }
    static Object array(Object item, int max) { return Map.of("type", "array", "items", item, "maxItems", max, "uniqueItems", true); }
    static Object date() { return Map.of("type", "string", "format", "date-time", "maxLength", 40); }
}
