package io.nebula.verification;

import com.networknt.schema.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.verification.RunProtocol.*;

/** F0 工具、策略和成果协议；只校验通用结构与关联，不替代业务规则或来源授权。 */
public final class ExecutionProtocol {
    public static final int MAX_TOOL_BYTES = 262_144;
    public static final int MAX_MODEL_BYTES = 16_384;
    private static final Set<String> FAILURES = Set.of("FAILED", "DENIED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED");
    private static final Map<String, Schema> REGISTERED = compile();
    private ExecutionProtocol() { }

    public record RequirementGap(String requirementId, String code, String kind, boolean blocking, List<String> allowedRemedies) {
        public RequirementGap {
            ids(requirementId, code); kind = oneOf(kind, "INPUT", "OUTPUT", "EXECUTION");
            allowedRemedies = uniqueIds(allowedRemedies, 128);
        }
    }
    public record RequirementResult(String requirementId, String subjectRef, String kind, String status,
                                    String reasonCode, List<String> evidenceRefs) {
        public RequirementResult {
            ids(requirementId, reasonCode); if (subjectRef != null) id(subjectRef);
            kind = oneOf(kind, "INPUT", "OUTPUT", "EXECUTION");
            status = oneOf(status, "MET", "UNMET", "UNKNOWN", "NOT_APPLICABLE"); evidenceRefs = uniqueIds(evidenceRefs, 2000);
        }
    }
    public record TaskAssessment(String schemaVersion, String decision, String phase, List<String> allowedToolIds,
                                 List<RequirementGap> gaps, Artifact clarification) {
        public TaskAssessment {
            version(schemaVersion); id(phase); decision = oneOf(decision, "CONTINUE", "CLARIFY", "FINALIZE", "FAIL");
            allowedToolIds = uniqueIds(allowedToolIds, 128); gaps = List.copyOf(gaps);
            uniqueIds(gaps.stream().map(RequirementGap::requirementId).toList(), 2000);
            if (!decision.equals("CONTINUE") && !allowedToolIds.isEmpty()) throw invalid("PHASE_TOOLS");
            if (decision.equals("CLARIFY") != (clarification != null)) throw invalid("CLARIFICATION");
            if (clarification != null && !clarification.type().equals("CLARIFICATION")) throw invalid("CLARIFICATION");
        }
        public void requireAuthority(Set<String> allowed) {
            if (!allowed.containsAll(allowedToolIds)) throw invalid("TOOL_AUTHORITY");
        }
    }
    public record SubjectCoverage(String subjectRef, String state, boolean complete, int returned, String reason, String nextCursor) {
        public SubjectCoverage {
            ids(subjectRef, reason); state = oneOf(state, "FOUND", "EMPTY", "FAILED", "DENIED", "DEFERRED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED");
            if (returned < 0 || complete != reason.equals("NONE")) throw invalid("SUBJECT_COVERAGE");
            if (state.equals("EMPTY") && (!complete || returned != 0)) throw invalid("SUBJECT_EMPTY");
            if (state.equals("FOUND") && returned == 0) throw invalid("SUBJECT_FOUND");
            if (!Set.of("FOUND", "EMPTY").contains(state) && (complete || returned != 0)) throw invalid("SUBJECT_FAILURE");
            if (nextCursor != null) {
                id(nextCursor);
                if (complete || !reason.equals("PAGE_REMAINING") || !state.equals("FOUND")) throw invalid("CURSOR");
            }
            if (reason.equals("PAGE_REMAINING") && nextCursor == null) throw invalid("CURSOR");
        }
    }
    public record Coverage(int requested, int returned, int modelReturned, boolean complete, String reason, List<SubjectCoverage> subjects) {
        public Coverage {
            id(reason); subjects = List.copyOf(subjects); uniqueIds(subjects.stream().map(SubjectCoverage::subjectRef).toList(), 2000);
            if (requested < 1 || requested != subjects.size() || returned < 0 || modelReturned < 0 || modelReturned > returned) throw invalid("COVERAGE_COUNT");
            long sum = subjects.stream().mapToLong(SubjectCoverage::returned).sum();
            if (sum != returned || complete != reason.equals("NONE")) throw invalid("COVERAGE_TOTAL");
            if (complete && (returned != modelReturned || subjects.stream().anyMatch(s -> !s.complete()))) throw invalid("COVERAGE_COMPLETE");
        }
    }
    public record Usage(int remoteRequests, int modelCalls, long chargedTokens, int estimatedAttempts) {
        public Usage {
            if (remoteRequests < 0 || modelCalls < 0 || chargedTokens < 0 || estimatedAttempts < 0 || estimatedAttempts > modelCalls
                    || modelCalls == 0 && chargedTokens != 0) throw invalid("USAGE");
        }
    }
    public record SourceTrace(String traceId, String sourceId, String bindingId, String scopeCheck, boolean dispatched,
                              String status, int returnedCount, long elapsedMillis, String versionState, String sourceVersion,
                              String partition, String errorCode) {
        public SourceTrace {
            ids(traceId, sourceId, bindingId); scopeCheck = oneOf(scopeCheck, "PASSED", "REJECTED", "NOT_CHECKED");
            status = resultStatus(status); versionState = oneOf(versionState, "KNOWN", "UNKNOWN");
            if (versionState.equals("KNOWN") != (sourceVersion != null)) throw invalid("SOURCE_VERSION");
            if (sourceVersion != null) id(sourceVersion); if (partition != null) id(partition); if (errorCode != null) id(errorCode);
            if (returnedCount < 0 || elapsedMillis < 0 || !dispatched && returnedCount != 0) throw invalid("SOURCE_COUNT");
            if (dispatched && !scopeCheck.equals("PASSED") || status.equals("SCOPE_REJECTED") && (!scopeCheck.equals("REJECTED") || dispatched)) throw invalid("SOURCE_SCOPE");
            if (Set.of("OK", "EMPTY", "PARTIAL").contains(status) && !dispatched) throw invalid("SOURCE_DISPATCH");
            if (FAILURES.contains(status) && (errorCode == null || returnedCount != 0)) throw invalid("SOURCE_ERROR");
            if (status.equals("EMPTY") && returnedCount != 0 || status.equals("OK") && returnedCount == 0) throw invalid("SOURCE_STATUS");
        }
    }
    public record ToolError(String code, boolean retryable) { public ToolError { id(code); } }
    public record ToolResult(String schemaVersion, String runId, String invocationId, String toolId, String status,
                             Map<String, Object> modelView, List<Artifact> artifacts, Coverage coverage, Usage usage,
                             List<SourceTrace> sourceTrace, ToolError error) {
        public ToolResult {
            version(schemaVersion); ids(runId, invocationId, toolId); status = resultStatus(status);
            modelView = immutableJson(modelView); bytes(json(modelView), MAX_MODEL_BYTES);
            artifacts = ExecutionProtocol.artifacts(artifacts); sourceTrace = List.copyOf(sourceTrace);
            uniqueIds(sourceTrace.stream().map(SourceTrace::traceId).toList(), 256);
            if (coverage == null || usage == null || sourceTrace.isEmpty()) throw invalid("TOOL_METADATA");
            if (status.equals("EMPTY") && (!coverage.complete() || coverage.returned() != 0 || !artifacts.isEmpty())) throw invalid("TOOL_EMPTY");
            if (status.equals("OK") && (!coverage.complete() || coverage.returned() == 0)) throw invalid("TOOL_OK");
            if (status.equals("PARTIAL") && coverage.complete()) throw invalid("TOOL_PARTIAL");
            if (FAILURES.contains(status) && (error == null || coverage.complete() || coverage.returned() != 0 || !artifacts.isEmpty())) throw invalid("TOOL_FAILURE");
            if (Set.of("OK", "EMPTY").contains(status) && error != null) throw invalid("TOOL_ERROR");
            if (coverage.complete() && sourceTrace.stream().anyMatch(t -> !Set.of("OK", "EMPTY").contains(t.status()))) throw invalid("TOOL_SOURCE_COMPLETE");
            if (status.equals("EMPTY") && sourceTrace.stream().anyMatch(t -> !t.status().equals("EMPTY"))) throw invalid("TOOL_SOURCE_EMPTY");
            String expectedStatus = status;
            if (FAILURES.contains(status) && coverage.subjects().stream().anyMatch(s -> !s.state().equals(expectedStatus))) throw invalid("TOOL_SUBJECT_FAILURE");
            boolean sent = sourceTrace.stream().anyMatch(SourceTrace::dispatched);
            if (!sent && (usage.remoteRequests() != 0 || usage.modelCalls() != 0 || usage.chargedTokens() != 0)) throw invalid("UNDISPATCHED_USAGE");
            if (status.equals("SCOPE_REJECTED") && (sent || sourceTrace.stream().anyMatch(t -> !t.status().equals("SCOPE_REJECTED")))) throw invalid("TOOL_SCOPE");
        }
    }
    public record TaskUpdate(String schemaVersion, String runId, Map<String, Object> state, List<Artifact> artifacts, List<Entity> entities) {
        public TaskUpdate {
            version(schemaVersion); id(runId); state = immutableJson(state); artifacts = ExecutionProtocol.artifacts(artifacts); entities = List.copyOf(entities);
            if (entities.size() > 2000 || Set.copyOf(entities).size() != entities.size()) throw invalid("ENTITY_INDEX");
        }
    }
    public record FinalizationResult(String schemaVersion, String outcome, List<Artifact> artifacts,
                                     List<RequirementResult> requirementResults, List<String> reasons) {
        public FinalizationResult {
            version(schemaVersion); outcome = oneOf(outcome, "COMPLETE", "PARTIAL", "REJECTED"); artifacts = ExecutionProtocol.artifacts(artifacts);
            requirementResults = requirements(requirementResults); reasons = uniqueIds(reasons, 128);
            if (outcome.equals("REJECTED") && (reasons.isEmpty() || !artifacts.isEmpty())) throw invalid("FINALIZATION_REJECTION");
            if (!outcome.equals("REJECTED") && artifacts.isEmpty()) throw invalid("ARTIFACT_REQUIRED");
        }
    }
    public record TerminalDecision(String schemaVersion, String outcome, String reasonCode, List<Artifact> artifacts,
                                   List<RequirementResult> requirementResults) {
        public TerminalDecision {
            version(schemaVersion); outcome = oneOf(outcome, "PARTIAL", "FAILED", "CANCELLED"); id(reasonCode);
            artifacts = ExecutionProtocol.artifacts(artifacts); requirementResults = requirements(requirementResults);
            if (outcome.equals("PARTIAL") && artifacts.isEmpty()) throw invalid("ARTIFACT_REQUIRED");
        }
    }

    /** 只有登记的任务 Schema 可以创建，公开 JSON 解码也必须重新经过同一 Schema。 */
    public static final class ValidatedProposal {
        private final String schemaId, schemaVersion;
        private final Map<String, Object> payload;
        private ValidatedProposal(String id, String version, Map<String, Object> payload) {
            this.schemaId = id; this.schemaVersion = version; this.payload = payload;
        }
        public String schemaId() { return schemaId; }
        public String schemaVersion() { return schemaVersion; }
        public Map<String, Object> payload() { return payload; }
    }
    public static final class ProposalContract {
        private final String schemaId, schemaVersion;
        private final Schema schema;
        private ProposalContract(String schemaId, String schemaVersion, Map<String, Object> rule) {
            ids(schemaId, schemaVersion); this.schemaId = schemaId; this.schemaVersion = schemaVersion;
            this.schema = SchemaRegistration.compile(json(rule));
        }
        public ValidatedProposal parse(String raw) {
            var payload = readObject(raw);
            if (!schema.validate(readTree(json(payload), MAX_PAYLOAD_BYTES)).isEmpty()) throw invalid("PROPOSAL_SCHEMA");
            return new ValidatedProposal(schemaId, schemaVersion, payload);
        }
        public ValidatedProposal read(String raw) {
            var tree = validate(raw, "validatedProposal", MAX_ENVELOPE_BYTES);
            if (!schemaId.equals(tree.get("schemaId").asString()) || !schemaVersion.equals(tree.get("schemaVersion").asString())) throw invalid("PROPOSAL_VERSION");
            return parse(tree.get("payload").toString());
        }
    }
    public static ProposalContract registerProposal(String schemaId, String schemaVersion, Map<String, Object> schema) {
        return new ProposalContract(schemaId, schemaVersion, schema);
    }

    public static String write(Object value) {
        String name = name(value); // 拒绝任意对象后再序列化，避免执行未知 getter。
        ObjectNode tree = value instanceof ValidatedProposal proposal ? valueTree(Map.of("schemaId", proposal.schemaId(),
                "schemaVersion", proposal.schemaVersion(), "payload", proposal.payload())) : valueTree(value);
        if (value instanceof TaskAssessment) omit(tree, "clarification");
        if (value instanceof ToolResult) {
            omit(tree, "error");
            tree.at("/coverage/subjects").forEach(subject -> omit((ObjectNode) subject, "nextCursor"));
            tree.get("sourceTrace").forEach(trace -> { omit((ObjectNode) trace, "sourceVersion"); omit((ObjectNode) trace, "partition"); omit((ObjectNode) trace, "errorCode"); });
        }
        if (tree.has("requirementResults")) tree.get("requirementResults").forEach(result -> omit((ObjectNode) result, "subjectRef"));
        String raw = tree.toString(); validate(raw, name, value instanceof ToolResult ? MAX_TOOL_BYTES : MAX_ENVELOPE_BYTES); return raw;
    }
    public static ToolResult readTool(String raw) { return decode(validate(raw, "toolResult", MAX_TOOL_BYTES), ToolResult.class); }
    public static TaskAssessment readAssessment(String raw) { return decode(validate(raw, "taskAssessment", MAX_ENVELOPE_BYTES), TaskAssessment.class); }
    public static TaskUpdate readUpdate(String raw) { return decode(validate(raw, "taskUpdate", MAX_ENVELOPE_BYTES), TaskUpdate.class); }
    public static FinalizationResult readFinalization(String raw) { return decode(validate(raw, "finalizationResult", MAX_ENVELOPE_BYTES), FinalizationResult.class); }
    public static TerminalDecision readTerminal(String raw) { return decode(validate(raw, "terminalDecision", MAX_ENVELOPE_BYTES), TerminalDecision.class); }

    /** 唯一模型回复投影，不序列化整个工具结果、私有制品、追踪或使用量。 */
    public static String modelReply(ToolResult result) {
        write(result);
        var tree = valueTree(Map.of("status", result.status(), "coverage", result.coverage(), "data", result.modelView()));
        tree.at("/coverage/subjects").forEach(subject -> omit((ObjectNode) subject, "nextCursor"));
        if (result.error() != null) tree.set("error", valueTree(result.error()));
        String raw = tree.toString(); bytes(raw, MAX_MODEL_BYTES); return raw;
    }

    private static List<Artifact> artifacts(List<Artifact> values) {
        values = List.copyOf(values); uniqueIds(values.stream().map(Artifact::artifactId).toList(), 128); return values;
    }
    private static List<RequirementResult> requirements(List<RequirementResult> values) {
        values = List.copyOf(values);
        if (values.size() > 2000 || values.stream().map(v -> List.of(v.requirementId(), v.subjectRef() == null ? "" : v.subjectRef())).distinct().count() != values.size()) throw invalid("REQUIREMENTS");
        return values;
    }
    private static String resultStatus(String value) { return oneOf(value, "OK", "EMPTY", "PARTIAL", "DENIED", "SCOPE_REJECTED", "FAILED", "TIMED_OUT", "CANCELLED"); }
    private static String oneOf(String value, String... allowed) { if (value == null || !List.of(allowed).contains(value)) throw invalid("ENUM"); return value; }
    private static String name(Object value) {
        if (value instanceof TaskAssessment) return "taskAssessment";
        if (value instanceof ToolResult) return "toolResult";
        if (value instanceof TaskUpdate) return "taskUpdate";
        if (value instanceof FinalizationResult) return "finalizationResult";
        if (value instanceof TerminalDecision) return "terminalDecision";
        if (value instanceof ValidatedProposal) return "validatedProposal";
        throw invalid("TYPE");
    }
    private static JsonNode validate(String raw, String name, int max) {
        var tree = readTree(raw, max); if (!REGISTERED.get(name).validate(tree).isEmpty()) throw invalid("SCHEMA"); return tree;
    }
    private static void omit(ObjectNode tree, String field) { if (tree.path(field).isNull()) tree.remove(field); }
    private static IllegalArgumentException invalid(String reason) { return new IllegalArgumentException("EXECUTION_PROTOCOL_" + reason); }
    public static Map<String, Map<String, Object>> schemas() { return ExecutionProtocolSchemas.schemas(); }
    private static Map<String, Schema> compile() {
        var schemas = new LinkedHashMap<String, Schema>(); schemas().forEach((name, value) -> schemas.put(name, SchemaRegistration.compile(json(value)))); return Map.copyOf(schemas);
    }
}
