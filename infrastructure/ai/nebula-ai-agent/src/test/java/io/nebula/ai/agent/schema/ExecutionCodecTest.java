package io.nebula.ai.agent.schema;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.artifact.EntityRef;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.model.ValidatedProposal.ProposalContract;
import io.nebula.ai.agent.tool.*;
import tools.jackson.databind.json.JsonMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.schema.ProtocolCodec.*;
import static org.assertj.core.api.Assertions.*;

class ExecutionCodecTest {
    @Test
    void limitsAreExplicitAndMayDifferBetweenApplications() {
        var original = tool("OK");
        var result = new AgentToolResult("1.0", "run", "call", "lookup", "OK",
                Map.of("text", "x".repeat(20_000)), original.artifacts(), original.coverage(), original.usage(), original.sourceTrace(), null);
        assertThatThrownBy(() -> ProtocolCodec.write(result)).hasMessage("RUN_PROTOCOL_TOOL_LIMITS_REQUIRED");
        assertThatThrownBy(() -> ProtocolCodec.modelReply(result, LIMITS)).hasMessage("RUN_PROTOCOL_BYTE_LIMIT");
        assertThat(ProtocolCodec.modelReply(result, new ToolResultLimits(100_000, 30_000))).contains("\"status\":\"OK\"");
        assertThatThrownBy(() -> new ToolResultLimits(100, 101)).hasMessage("INVALID_TOOL_RESULT_LIMITS");
    }

    static final int MAX_TOOL_BYTES = 262_144;
    static final int MAX_MODEL_BYTES = 16_384;
    static final ToolResultLimits LIMITS = new ToolResultLimits(MAX_TOOL_BYTES, MAX_MODEL_BYTES);
    static String write(Object value) {
        return value instanceof AgentToolResult tool ? ProtocolCodec.writeTool(tool, LIMITS) : ProtocolCodec.write(value);
    }
    static AgentToolResult readTool(String raw) { return ProtocolCodec.readTool(raw, LIMITS); }
    static String modelReply(AgentToolResult result) { return ProtocolCodec.modelReply(result, LIMITS); }
    static ProposalContract registerProposal(String id, String version, Map<String, Object> schema) {
        return ValidatedProposal.register(id, version, schema);
    }
    static JsonNode readTree(String raw, int limit) {
        assertThat(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(limit);
        return JsonMapper.shared().readTree(raw);
    }
    static Artifact artifact(String type) {
        return new Artifact("artifact", type, "1.0", Map.of("value", "user-visible-not-for-model"), List.of("e1"), "COMPLETE", "2026-09-06T00:00:00Z");
    }
    static ProposalContract proposal() {
        return registerProposal("proposal", "v1", Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string", "maxLength", 100)),
                "required", List.of("answer"), "additionalProperties", false));
    }
    static AgentToolResult tool(String status) {
        boolean complete = Set.of("OK", "EMPTY").contains(status), useful = Set.of("OK", "PARTIAL").contains(status);
        boolean sent = !Set.of("DENIED", "SCOPE_REJECTED").contains(status);
        String reason = complete ? "NONE" : useful ? "BYTE_LIMIT" : status;
        var coverage = new ToolCoverage(1, useful ? 1 : 0, status.equals("OK") ? 1 : 0, complete, reason,
                List.of(new SubjectCoverage("c1", useful ? "FOUND" : status, complete || useful, useful ? 1 : 0, complete || useful ? "NONE" : reason, null)));
        return new AgentToolResult("1.0", "run", "call", "lookup", status, useful ? Map.of("text", "public") : Map.of(), useful ? List.of(artifact("RECORDS")) : List.of(),
                coverage, new ToolUsage(sent ? 1 : 0, 0, 0, 0), List.of(new SourceTrace("trace", "source", "binding", status.equals("SCOPE_REJECTED") ? "REJECTED" : sent ? "PASSED" : "NOT_CHECKED",
                sent, status, useful ? 1 : 0, 0, "UNKNOWN", null, null, !complete && !useful ? status : null)), !complete && !useful ? new ToolError(status, false) : null);
    }
    static Object value(String kind) {
        var requirements = List.of(new RequirementResult("match", "c1", "OUTPUT", "UNKNOWN", "MISSING_RECORD", List.of()));
        return switch (kind) {
            case "taskAssessment" -> new TaskAssessment("1.0", "CLARIFY", "UNDERSTAND", List.of(), List.of(new RequirementGap("category", "REQUIRED", "INPUT", true, List.of())), artifact("CLARIFICATION"));
            case "toolResult" -> tool("OK");
            case "taskUpdate" -> new TaskUpdate("1.0", "run", Map.of("facts", List.of()), List.of(artifact("REPORT")), List.of(new EntityRef("source", "SERVICE", "c1")));
            case "finalizationResult" -> new FinalizationResult("1.0", "PARTIAL", List.of(artifact("REPORT")), requirements, List.of("GAPS"));
            case "terminalDecision" -> new TerminalDecision("1.0", "PARTIAL", "INTERRUPTED", List.of(artifact("REPORT")), requirements);
            case "validatedProposal" -> proposal().parse("{\"answer\":\"grounded\"}");
            default -> throw new IllegalArgumentException(kind);
        };
    }
    static Object read(String kind, String raw) {
        return switch (kind) {
            case "taskAssessment" -> readAssessment(raw); case "toolResult" -> readTool(raw); case "taskUpdate" -> readUpdate(raw);
            case "finalizationResult" -> readFinalization(raw); case "terminalDecision" -> readTerminal(raw); case "validatedProposal" -> proposal().read(raw);
            default -> throw new IllegalArgumentException(kind);
        };
    }
    @ParameterizedTest @ValueSource(strings = {"taskAssessment", "toolResult", "taskUpdate", "finalizationResult", "terminalDecision", "validatedProposal"})
    void allPublicValuesRoundTripAndEveryNestedRequiredFieldIsClosed(String kind) {
        String raw = write(value(kind)); assertThat(write(read(kind, raw))).isEqualTo(raw);
        var root = (ObjectNode) readTree(raw, ProtocolJson.MAX_ENVELOPE_BYTES);
        var schema = readTree(ProtocolJson.write(schemas().get(kind)), ProtocolJson.MAX_PAYLOAD_BYTES);
        verify(root, schema, root, "", kind);
    }
    private static void verify(JsonNode current, JsonNode rule, ObjectNode root, String path, String kind) {
        if (current.isArray()) { for (int i = 0; i < current.size(); i++) verify(current.get(i), rule.get("items"), root, path + "/" + i, kind); return; }
        if (!current.isObject() || !rule.has("required")) return;
        for (JsonNode required : rule.get("required")) {
            String key = required.asString(); var missing = root.deepCopy(); ((ObjectNode) missing.at(path)).remove(key);
            assertThatThrownBy(() -> read(kind, missing.toString())).isInstanceOf(RuntimeException.class);
            var nil = root.deepCopy(); ((ObjectNode) nil.at(path)).putNull(key);
            assertThatThrownBy(() -> read(kind, nil.toString())).isInstanceOf(RuntimeException.class);
        }
        var extra = root.deepCopy(); ((ObjectNode) extra.at(path)).put("foreignOwner", "other");
        assertThatThrownBy(() -> read(kind, extra.toString())).isInstanceOf(RuntimeException.class);
        current.properties().forEach(field -> verify(field.getValue(), rule.get("properties").get(field.getKey()), root, path + "/" + field.getKey(), kind));
    }
    @ParameterizedTest @ValueSource(strings = {"OK", "EMPTY", "PARTIAL", "DENIED", "SCOPE_REJECTED", "FAILED", "TIMED_OUT", "CANCELLED"})
    void everySourceOutcomeRemainsDistinctThroughSerializationAndModelProjection(String status) {
        var result = readTool(write(tool(status))); assertThat(result.status()).isEqualTo(status);
        assertThat(modelReply(result)).contains("\"status\":\"" + status + "\"").doesNotContain("sourceTrace", "chargedTokens", "user-visible-not-for-model", "binding");
        if (Set.of("DENIED", "SCOPE_REJECTED").contains(status)) assertThat(result.usage()).isEqualTo(new ToolUsage(0, 0, 0, 0));
    }
    @ParameterizedTest @ValueSource(strings = {"missingError", "emptyFailure", "completeFailure", "wrongTotal", "wrongVisible", "missingSubject", "duplicateSubject", "knownWithoutVersion", "unknownWithVersion", "scopeSent", "scopeNotChecked", "fakeUsage", "fakeEmptyTrace", "fakeHealthyTrace"})
    void inconsistentCoverageTraceAndUsageCannotBecomeAnAcceptedResult(String fault) {
        var tree = (ObjectNode) readTree(write(tool(fault.equals("fakeHealthyTrace") ? "OK" : "SCOPE_REJECTED")), MAX_TOOL_BYTES);
        var coverage = (ObjectNode) tree.get("coverage"); var trace = (ObjectNode) tree.at("/sourceTrace/0");
        switch (fault) {
            case "missingError" -> tree.remove("error"); case "emptyFailure" -> tree.put("status", "EMPTY");
            case "completeFailure" -> coverage.put("complete", true).put("reason", "NONE");
            case "wrongTotal" -> coverage.put("returned", 1); case "wrongVisible" -> coverage.put("modelReturned", 1);
            case "missingSubject" -> tree.withObject("coverage").putArray("subjects");
            case "duplicateSubject" -> ((tools.jackson.databind.node.ArrayNode) coverage.get("subjects")).add(coverage.at("/subjects/0"));
            case "knownWithoutVersion" -> trace.put("versionState", "KNOWN"); case "unknownWithVersion" -> trace.put("sourceVersion", "v1");
            case "scopeSent" -> trace.put("dispatched", true); case "scopeNotChecked" -> trace.put("scopeCheck", "NOT_CHECKED");
            case "fakeUsage" -> ((ObjectNode) tree.get("usage")).put("remoteRequests", 1);
            case "fakeEmptyTrace" -> tree.put("status", "EMPTY");
            case "fakeHealthyTrace" -> trace.put("status", "PARTIAL");
        }
        assertThatThrownBy(() -> readTool(tree.toString())).isInstanceOf(RuntimeException.class);
    }
    /** NB-D03 合法样例：同 run 内复用更早调用 call-0 的来源观测，未派发、零用量、范围复核 PASSED。 */
    static AgentToolResult reusedTool() {
        var coverage = new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage("c1", "FOUND", true, 1, "NONE", null)));
        return new AgentToolResult("1.0", "run", "call", "lookup", "OK", Map.of("text", "public"), List.of(artifact("RECORDS")), coverage,
                new ToolUsage(0, 0, 0, 0), List.of(new SourceTrace("trace", "source", "binding", "PASSED", false, "OK", 1, 0, "KNOWN", "v1", null, null, "call-0")), null);
    }
    @Test void reusedObservationRoundTripsWithoutDispatchOrUsageAndStaysOutOfTheModelReply() {
        var original = reusedTool(); String raw = write(original);
        assertThat(raw).contains("\"reusedFromInvocationId\":\"call-0\"");
        var result = readTool(raw); assertThat(result).isEqualTo(original);
        assertThat(result.sourceTrace().getFirst().reused()).isTrue();
        assertThat(modelReply(result)).contains("\"status\":\"OK\"").doesNotContain("reusedFromInvocationId", "call-0");
        assertThat(write(tool("OK"))).doesNotContain("reusedFromInvocationId");
    }
    @ParameterizedTest @ValueSource(strings = {"reusedDispatched", "reusedSelf", "reusedFailure", "reusedScopeNotChecked", "reusedWithErrorCode", "reusedBlankId", "undispatchedWithoutReuse"})
    void reusedObservationCannotBeForgedFromADispatchFailureOrTheCurrentInvocation(String fault) {
        var tree = (ObjectNode) readTree(write(reusedTool()), MAX_TOOL_BYTES); var trace = (ObjectNode) tree.at("/sourceTrace/0");
        switch (fault) {
            case "reusedDispatched" -> trace.put("dispatched", true);
            case "reusedSelf" -> trace.put("reusedFromInvocationId", "call");
            case "reusedFailure" -> { tree.put("status", "FAILED"); trace.put("status", "FAILED").put("returnedCount", 0).put("errorCode", "SOURCE_FAILED"); }
            case "reusedScopeNotChecked" -> trace.put("scopeCheck", "NOT_CHECKED");
            case "reusedWithErrorCode" -> trace.put("errorCode", "SOURCE_FAILED");
            case "reusedBlankId" -> trace.put("reusedFromInvocationId", " ");
            case "undispatchedWithoutReuse" -> trace.remove("reusedFromInvocationId");
        }
        assertThatThrownBy(() -> readTool(tree.toString())).isInstanceOf(RuntimeException.class);
    }
    /** NB-D02 冻结：工具、来源、主体三层状态表与 Schema 枚举逐项一致；DENIED 可发生在派发后，SCOPE_REJECTED 恒在派发前。 */
    @Test void frozenEightStatusTablesMatchTheSchemaAndDistinguishDeniedFromScopeRejected() {
        var schema = readTree(ProtocolJson.write(schemas().get("toolResult")), ProtocolJson.MAX_PAYLOAD_BYTES);
        List<String> statuses = List.of("OK", "EMPTY", "PARTIAL", "DENIED", "SCOPE_REJECTED", "FAILED", "TIMED_OUT", "CANCELLED");
        List<String> subjectStates = List.of("FOUND", "EMPTY", "FAILED", "DENIED", "DEFERRED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED");
        assertThat(schema.at("/properties/status/enum").valueStream().map(JsonNode::asString).toList()).isEqualTo(statuses);
        assertThat(schema.at("/properties/sourceTrace/items/properties/status/enum").valueStream().map(JsonNode::asString).toList()).isEqualTo(statuses);
        assertThat(schema.at("/properties/coverage/properties/subjects/items/properties/state/enum").valueStream().map(JsonNode::asString).toList()).isEqualTo(subjectStates);
        assertThat(schema.at("/properties/sourceTrace/items/required").valueStream().map(JsonNode::asString).toList()).doesNotContain("reusedFromInvocationId");
        assertThat(io.nebula.ai.agent.internal.ExecutionValues.FAILURES).containsExactlyInAnyOrder("FAILED", "DENIED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED");
        // 来源自报权限失败：派发后 DENIED 合法，用量可计。
        var deniedAfterDispatch = new SourceTrace("trace", "source", "binding", "PASSED", true, "DENIED", 0, 3, "UNKNOWN", null, null, "SOURCE_DENIED");
        var denied = tool("DENIED");
        assertThatCode(() -> readTool(write(new AgentToolResult("1.0", "run", "call", "lookup", "DENIED", Map.of(), List.of(), denied.coverage(),
                new ToolUsage(1, 0, 0, 0), List.of(deniedAfterDispatch), new ToolError("SOURCE_DENIED", false))))).doesNotThrowAnyException();
        // 范围拒绝只能发生在派发前：派发后的 SCOPE_REJECTED 在来源层即非法。
        assertThatThrownBy(() -> new SourceTrace("trace", "source", "binding", "PASSED", true, "SCOPE_REJECTED", 0, 3, "UNKNOWN", null, null, "SCOPE_REJECTED")).hasMessage("RUN_PROTOCOL_SOURCE_SCOPE");
        assertThatThrownBy(() -> new SourceTrace("trace", "source", "binding", "REJECTED", false, "DENIED", 0, 0, "UNKNOWN", null, null, "X")).hasMessage("RUN_PROTOCOL_SOURCE_SCOPE");
    }
    @Test void proposalRequiresTheSelectedSchemaBeforeSemanticConsumption() {
        for (String raw : List.of("{broken", "{\"answer\":1}", "{}", "{\"answer\":\"x\",\"owner\":\"other\"}", "{\"answer\":\"x\",\"answer\":\"y\"}")) {
            assertThatThrownBy(() -> proposal().parse(raw)).isInstanceOf(RuntimeException.class);
        }
        String valid = write(value("validatedProposal"));
        assertThatThrownBy(() -> proposal().read(valid.replace("\"v1\"", "\"v2\""))).isInstanceOf(IllegalArgumentException.class);
        assertThat(ValidatedProposal.class.getDeclaredConstructors()).allMatch(c -> java.lang.reflect.Modifier.isPrivate(c.getModifiers()));
    }
    @Test void policyCannotAddToolsBudgetFieldsOrClaimAnEmptyPartialArtifact() {
        var assessment = new TaskAssessment("1.0", "CONTINUE", "VERIFY", List.of("lookup"), List.of(), null);
        assertThatCode(() -> assessment.requireAuthority(Set.of("lookup"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> assessment.requireAuthority(Set.of())).isInstanceOf(IllegalArgumentException.class);
        var tree = (ObjectNode) readTree(write(assessment), ProtocolJson.MAX_ENVELOPE_BYTES); tree.put("maxModelCalls", 99);
        assertThatThrownBy(() -> readAssessment(tree.toString())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TaskAssessment("1.0", "FINALIZE", "FINALIZE", List.of("lookup"), List.of(), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FinalizationResult("1.0", "PARTIAL", List.of(), List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TerminalDecision("1.0", "PARTIAL", "STOP", List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThat(readTerminal(write(new TerminalDecision("1.0", "CANCELLED", "USER_CANCELLED", List.of(artifact("REPORT")), List.of()))).artifacts()).hasSize(1);
    }
    @Test void exactValuesNullsAndPayloadIsolationRemainImmutable() {
        var fields = new LinkedHashMap<String, Object>(); fields.put("unknown", null); fields.put("number", new java.math.BigDecimal("25.0000000000000001"));
        var update = new TaskUpdate("1.0", "run", fields, List.of(), List.of()); fields.clear();
        assertThat(write(update)).contains("\"unknown\":null", "25.0000000000000001");
        assertThatThrownBy(() -> update.state().put("x", true)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(readUpdate(write(update))).isEqualTo(update);
        assertThatThrownBy(() -> write(new Object())).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void toolAndModelEnvelopeLimitsIncludeMetadataAndRejectBeforeParsing() {
        assertThatThrownBy(() -> readTool(" ".repeat(MAX_TOOL_BYTES + 1))).isInstanceOf(IllegalArgumentException.class);
        var original = tool("OK");
        var large = new AgentToolResult("1.0", "run", "call", "lookup", "OK", Map.of("text", "x".repeat(MAX_MODEL_BYTES - 11)),
                original.artifacts(), original.coverage(), original.usage(), original.sourceTrace(), null);
        assertThatThrownBy(() -> modelReply(large)).isInstanceOf(IllegalArgumentException.class);
        var artifact = new Artifact("huge", "RECORDS", "1.0", Map.of("text", "x".repeat(MAX_TOOL_BYTES)), List.of(), "COMPLETE", "2026-09-06T00:00:00Z");
        var huge = new AgentToolResult("1.0", "run", "call", "lookup", "OK", Map.of(), List.of(artifact), original.coverage(), original.usage(), original.sourceTrace(), null);
        assertThatThrownBy(() -> write(huge)).isInstanceOf(IllegalArgumentException.class);
    }
}
