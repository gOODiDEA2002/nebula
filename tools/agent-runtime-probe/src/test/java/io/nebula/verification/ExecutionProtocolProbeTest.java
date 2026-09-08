package io.nebula.verification;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.verification.ExecutionProtocol.*;
import static org.assertj.core.api.Assertions.*;

class ExecutionProtocolProbeTest {
    static RunProtocol.Artifact artifact(String type) {
        return new RunProtocol.Artifact("artifact", type, "1.0", Map.of("value", "user-visible-not-for-model"), List.of("e1"), "COMPLETE", "2026-09-06T00:00:00Z");
    }
    static ProposalContract proposal() {
        return registerProposal("proposal", "v1", Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string", "maxLength", 100)),
                "required", List.of("answer"), "additionalProperties", false));
    }
    static ToolResult tool(String status) {
        boolean complete = Set.of("OK", "EMPTY").contains(status), useful = Set.of("OK", "PARTIAL").contains(status);
        boolean sent = !Set.of("DENIED", "SCOPE_REJECTED").contains(status);
        String reason = complete ? "NONE" : useful ? "BYTE_LIMIT" : status;
        var coverage = new Coverage(1, useful ? 1 : 0, status.equals("OK") ? 1 : 0, complete, reason,
                List.of(new SubjectCoverage("c1", useful ? "FOUND" : status, complete || useful, useful ? 1 : 0, complete || useful ? "NONE" : reason, null)));
        return new ToolResult("1.0", "run", "call", "lookup", status, useful ? Map.of("text", "public") : Map.of(), useful ? List.of(artifact("RECORDS")) : List.of(),
                coverage, new Usage(sent ? 1 : 0, 0, 0, 0), List.of(new SourceTrace("trace", "source", "binding", status.equals("SCOPE_REJECTED") ? "REJECTED" : sent ? "PASSED" : "NOT_CHECKED",
                sent, status, useful ? 1 : 0, 0, "UNKNOWN", null, null, !complete && !useful ? status : null)), !complete && !useful ? new ToolError(status, false) : null);
    }
    static Object value(String kind) {
        var requirements = List.of(new RequirementResult("match", "c1", "OUTPUT", "UNKNOWN", "MISSING_RECORD", List.of()));
        return switch (kind) {
            case "taskAssessment" -> new TaskAssessment("1.0", "CLARIFY", "UNDERSTAND", List.of(), List.of(new RequirementGap("category", "REQUIRED", "INPUT", true, List.of())), artifact("CLARIFICATION"));
            case "toolResult" -> tool("OK");
            case "taskUpdate" -> new TaskUpdate("1.0", "run", Map.of("facts", List.of()), List.of(artifact("REPORT")), List.of(new RunProtocol.Entity("source", "COMPANY", "c1")));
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
        var root = (ObjectNode) RunProtocol.readTree(raw, RunProtocol.MAX_ENVELOPE_BYTES);
        var schema = RunProtocol.readTree(RunProtocol.json(schemas().get(kind)), RunProtocol.MAX_PAYLOAD_BYTES);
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
        if (Set.of("DENIED", "SCOPE_REJECTED").contains(status)) assertThat(result.usage()).isEqualTo(new Usage(0, 0, 0, 0));
    }
    @ParameterizedTest @ValueSource(strings = {"missingError", "emptyFailure", "completeFailure", "wrongTotal", "wrongVisible", "missingSubject", "duplicateSubject", "knownWithoutVersion", "unknownWithVersion", "scopeSent", "scopeNotChecked", "fakeUsage", "fakeEmptyTrace", "fakeHealthyTrace"})
    void inconsistentCoverageTraceAndUsageCannotBecomeAnAcceptedResult(String fault) {
        var tree = (ObjectNode) RunProtocol.readTree(write(tool(fault.equals("fakeHealthyTrace") ? "OK" : "SCOPE_REJECTED")), MAX_TOOL_BYTES);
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
        var tree = (ObjectNode) RunProtocol.readTree(write(assessment), RunProtocol.MAX_ENVELOPE_BYTES); tree.put("maxModelCalls", 99);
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
        var large = new ToolResult("1.0", "run", "call", "lookup", "OK", Map.of("text", "x".repeat(MAX_MODEL_BYTES - 11)),
                original.artifacts(), original.coverage(), original.usage(), original.sourceTrace(), null);
        assertThatThrownBy(() -> modelReply(large)).isInstanceOf(IllegalArgumentException.class);
        var artifact = new RunProtocol.Artifact("huge", "RECORDS", "1.0", Map.of("text", "x".repeat(MAX_TOOL_BYTES)), List.of(), "COMPLETE", "2026-09-06T00:00:00Z");
        var huge = new ToolResult("1.0", "run", "call", "lookup", "OK", Map.of(), List.of(artifact), original.coverage(), original.usage(), original.sourceTrace(), null);
        assertThatThrownBy(() -> write(huge)).isInstanceOf(IllegalArgumentException.class);
    }
}
