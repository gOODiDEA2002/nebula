package io.nebula.ai.agent.schema;

import io.nebula.ai.agent.artifact.EntityRef;
import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.TaskPolicyVersion;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class ProtocolCodecTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static AgentRunRequest request(Map<String, Object> input) {
        return new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", input,
                AgentRunRequest.hash("task", "v1", input, null), null);
    }
    static AgentRunSnapshot snapshot() {
        var descriptor = new ToolCatalogSnapshot.Descriptor("lookup", "local.v1", "lookup_wire", "catalog-v1", true,
                Set.of("read"), ToolCatalogSnapshot.DataClass.PUBLIC, "projection-v1",
                Map.of("type", "object", "additionalProperties", false), Map.of("type", "object"), Map.of("version", "v1"));
        var limits = new ExecutionBudget.Limits(8, 64, 128, 400_000, 40_000);
        var deadlines = new ExecutionBudget.Deadlines(60_000, 90_000, 120_000, 1);
        var budget = new ExecutionBudget(limits, deadlines, () -> 0);
        return new AgentRunSnapshot("1.0", "run", 0, "RUNNING", request(Map.of("query", "受控查询")),
                new TaskPolicyVersion("task", "v1", "catalog-v1", "v1", "v1", "projection-v1"), List.of(descriptor),
                new AgentBudgetSnapshot(limits, deadlines, budget.snapshot(), 0, 2), "VERIFY", Map.of("facts", List.of()),
                List.of(), List.of(new EntityRef("example", "SERVICE", "service-1")),
                "2026-09-06T00:03:00Z", "2026-09-06T00:02:00Z", 0, null);
    }
    @Test void requestAndCompleteSnapshotRoundTripThroughTheRegisteredRules() {
        var value = snapshot();
        assertThat(ProtocolCodec.readSnapshot(ProtocolCodec.write(value))).isEqualTo(value);
        assertThat(ProtocolCodec.readRequest(ProtocolCodec.write(value.request()))).isEqualTo(value.request());
        assertThat(ProtocolCodec.schemas()).hasSize(12);
        ProtocolCodec.schemas().values().forEach(schema -> assertThat(SchemaRegistry.compile(JSON.writeValueAsString(schema)).metrics().nodes()).isLessThanOrEqualTo(512));
        var largePayload = Map.<String, Object>of("values", java.util.Collections.nCopies(12_000, Map.of("value", true)));
        var large = new AgentRunSnapshot(value.schemaVersion(), value.runId(), value.revision(), value.status(),
                request(largePayload), value.policy(), value.catalog(), value.budget(), value.phase(), largePayload,
                value.artifacts(), value.entities(), value.leaseUntil(), value.runDeadline(), value.eventSequence(), value.reasonCode());
        assertThat(ProtocolCodec.fingerprint(large))
                .isEqualTo(ProtocolCodec.fingerprint(ProtocolCodec.readSnapshot(ProtocolCodec.write(large))));
    }
    @Test void inputNullsAndExactNumbersSurviveAndCallersCannotMutateThem() {
        var nested = new LinkedHashMap<String, Object>(); nested.put("unknown", null); nested.put("score", new BigDecimal("25.0000000000000001"));
        var list = new ArrayList<Object>(List.of(nested));
        var input = new LinkedHashMap<String, Object>(); input.put("values", list);
        var value = request(input); nested.put("score", 0); list.clear(); input.clear();
        String encoded = ProtocolCodec.write(value);
        assertThat(encoded).contains("\"unknown\":null", "25.0000000000000001").doesNotContain("previousSnapshotRef");
        assertThat(ProtocolCodec.readRequest(encoded)).isEqualTo(value);
        assertThatThrownBy(() -> value.input().put("extra", true)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((List<?>) value.input().get("values")).clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(AgentRunRequest.hash("task", "v1", Map.of("n", new BigDecimal("25.00")), null))
                .isEqualTo(AgentRunRequest.hash("task", "v1", Map.of("n", 25), null));
        assertThat(AgentRunRequest.hash("task", "v1", Map.of("n", new BigDecimal("25.0000000000000001")), null))
                .isNotEqualTo(AgentRunRequest.hash("task", "v1", Map.of("n", 25), null));
    }
    @ParameterizedTest @ValueSource(strings = {"request", "snapshot"})
    void everyRequiredEnvelopeFieldCannotBeMissingOrNullAndForeignFieldsAreRejected(String kind) {
        String name = kind.equals("request") ? "runRequest" : "runSnapshot";
        var original = (ObjectNode) JSON.readTree(ProtocolCodec.write(kind.equals("request") ? snapshot().request() : snapshot()));
        var rule = JSON.valueToTree(ProtocolCodec.schemas().get(name));
        verifyFields(original, rule, original, "", kind);
    }
    private static void verifyFields(ObjectNode current, JsonNode rule, ObjectNode root, String path, String kind) {
        for (JsonNode required : rule.path("required")) {
            String key = required.asString(); var missing = root.deepCopy(); ((ObjectNode) missing.at(path)).remove(key);
            assertInvalid(kind, missing.toString());
            var nil = root.deepCopy(); ((ObjectNode) nil.at(path)).putNull(key); assertInvalid(kind, nil.toString());
        }
        var extra = root.deepCopy(); ((ObjectNode) extra.at(path)).put("foreignOwner", "user-2"); assertInvalid(kind, extra.toString());
        current.properties().forEach(entry -> {
            JsonNode childRule = rule.path("properties").path(entry.getKey());
            if (entry.getValue().isObject() && childRule.has("required")) verifyFields((ObjectNode) entry.getValue(), childRule, root, path + "/" + entry.getKey(), kind);
        });
    }
    private static void assertInvalid(String kind, String raw) {
        assertThatThrownBy(() -> { if (kind.equals("request")) ProtocolCodec.readRequest(raw); else ProtocolCodec.readSnapshot(raw); }).isInstanceOf(RuntimeException.class);
    }
    @ParameterizedTest @ValueSource(strings = {"version", "hash", "run", "task", "policy", "sequence", "revision", "utc", "status", "partial", "catalog", "wire", "binding", "entity", "repairs", "counter", "reserve", "tokens", "descriptorSchema"})
    void corruptMetadataCannotBecomeAReadableSnapshot(String corruption) {
        var tree = (ObjectNode) JSON.readTree(ProtocolCodec.write(snapshot()));
        switch (corruption) {
            case "version" -> tree.put("schemaVersion", "2.0");
            case "hash" -> ((ObjectNode) tree.get("request")).put("inputHash", "b".repeat(64));
            case "run" -> tree.put("runId", "other");
            case "task" -> ((ObjectNode) tree.get("policy")).put("taskDefinitionId", "other");
            case "policy" -> ((ObjectNode) tree.get("policy")).put("projectionPolicyVersion", "other");
            case "sequence" -> tree.put("eventSequence", 1);
            case "revision" -> tree.put("revision", EventPosition.MAX_REVISION + 1);
            case "utc" -> tree.put("leaseUntil", "2026-09-06T00:03:00+00:00");
            case "status" -> tree.put("status", "FINISHED");
            case "partial" -> tree.put("status", "PARTIAL");
            case "catalog" -> ((ObjectNode) tree.at("/catalog/0")).put("catalogRevision", "other");
            case "wire", "binding" -> {
                var second = tree.at("/catalog/0").deepCopy(); ((ObjectNode) second).put("toolId", "second");
                ((ObjectNode) second).put(corruption.equals("wire") ? "bindingId" : "wireName", "second");
                ((tools.jackson.databind.node.ArrayNode) tree.get("catalog")).add(second);
            }
            case "entity" -> ((tools.jackson.databind.node.ArrayNode) tree.get("entities")).add(tree.at("/entities/0"));
            case "repairs" -> ((ObjectNode) tree.get("budget")).put("proposalRepairs", 3);
            case "counter" -> ((ObjectNode) tree.at("/budget/counters")).put("models", -1);
            case "reserve" -> ((ObjectNode) tree.at("/budget/counters")).put("reservedModels", 8);
            case "tokens" -> ((ObjectNode) tree.at("/budget/counters")).put("chargedTokens", 400_001);
            case "descriptorSchema" -> ((ObjectNode) tree.at("/catalog/0/inputSchema")).put("$ref", "https://untrusted.invalid/schema");
        }
        assertInvalid("snapshot", tree.toString());
    }
    @Test void schemaAndPayloadResourcesAreBoundedWithoutDeletingUnknownValues() {
        var exact = Map.<String, Object>of("text", "x".repeat(ProtocolJson.MAX_PAYLOAD_BYTES - 11));
        assertThat(ProtocolJson.write(exact).getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(ProtocolJson.MAX_PAYLOAD_BYTES);
        assertThat(ProtocolCodec.readRequest(ProtocolCodec.write(request(exact))).input()).isEqualTo(exact);
        assertThatThrownBy(() -> request(Map.of("text", "x".repeat(ProtocolJson.MAX_PAYLOAD_BYTES - 10)))).isInstanceOf(IllegalArgumentException.class);
        assertInvalid("snapshot", " ".repeat(ProtocolJson.MAX_ENVELOPE_BYTES + 1));
        String raw = ProtocolCodec.write(snapshot()); assertInvalid("snapshot", raw.replace("\"revision\":0", "\"revision\":0,\"revision\":0"));
        Map<String, Object> deep = Map.of(); for (int i = 0; i < 34; i++) deep = Map.of("child", deep);
        var tooDeep = deep; assertThatThrownBy(() -> request(tooDeep)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(Map.of("value", Double.NaN))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(Map.of("value", new Object()))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void observedTokenOverflowRemainsExactAndCannotBeSilentlyResetToZero() {
        var value = snapshot().budget();
        var counters = new ExecutionBudget.Snapshot(1, 0, 0, 0, 0, Long.MAX_VALUE, 0, true, 1, "TOKEN_BOUND_VIOLATION");
        assertThat(new AgentBudgetSnapshot(value.limits(), value.deadlines(), counters, 0, 2).counters().chargedTokens()).isEqualTo(Long.MAX_VALUE);
        assertThatThrownBy(() -> new AgentBudgetSnapshot(value.limits(), value.deadlines(),
                new ExecutionBudget.Snapshot(1, 0, 0, 0, 0, Long.MAX_VALUE, 0, true, 1, null), 0, 2)).isInstanceOf(IllegalArgumentException.class);
    }
}
