package io.nebula.verification;

import java.util.Map;

import static io.nebula.verification.RunProtocolSchemas.*;

/** 应用内容仍开放为 JSON object，其余协议字段封闭并登记到同一校验器。 */
final class ExecutionProtocolSchemas {
    private ExecutionProtocolSchemas() { }
    static Map<String, Map<String, Object>> schemas() {
        var bool = Map.of("type", "boolean");
        var gap = object("requirementId", id(), "code", id(), "kind", enumeration("INPUT", "OUTPUT", "EXECUTION"), "blocking", bool, "allowedRemedies", array(id(), 128));
        var assessment = object("schemaVersion", constant("1.0"), "decision", enumeration("CONTINUE", "CLARIFY", "FINALIZE", "FAIL"),
                "phase", id(), "allowedToolIds", array(id(), 128), "gaps", array(gap, 2000)); optional(assessment, "clarification", artifact());
        var subject = object("subjectRef", id(), "state", enumeration("FOUND", "EMPTY", "FAILED", "DENIED", "DEFERRED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED"),
                "complete", bool, "returned", count(), "reason", id()); optional(subject, "nextCursor", id());
        var coverage = object("requested", count(), "returned", count(), "modelReturned", count(), "complete", bool, "reason", id(), "subjects", array(subject, 2000));
        var usage = object("remoteRequests", count(), "modelCalls", count(), "chargedTokens", longCount(0), "estimatedAttempts", count());
        var status = enumeration("OK", "EMPTY", "PARTIAL", "DENIED", "SCOPE_REJECTED", "FAILED", "TIMED_OUT", "CANCELLED");
        var trace = object("traceId", id(), "sourceId", id(), "bindingId", id(), "scopeCheck", enumeration("PASSED", "REJECTED", "NOT_CHECKED"),
                "dispatched", bool, "status", status, "returnedCount", count(), "elapsedMillis", longCount(0), "versionState", enumeration("KNOWN", "UNKNOWN"));
        optional(trace, "sourceVersion", id()); optional(trace, "partition", id()); optional(trace, "errorCode", id());
        var tool = object("schemaVersion", constant("1.0"), "runId", id(), "invocationId", id(), "toolId", id(), "status", status,
                "modelView", jsonObject(), "artifacts", array(artifact(), 128), "coverage", coverage, "usage", usage, "sourceTrace", array(trace, 256));
        optional(tool, "error", object("code", id(), "retryable", bool));
        var requirement = object("requirementId", id(), "kind", enumeration("INPUT", "OUTPUT", "EXECUTION"),
                "status", enumeration("MET", "UNMET", "UNKNOWN", "NOT_APPLICABLE"), "reasonCode", id(), "evidenceRefs", array(id(), 2000)); optional(requirement, "subjectRef", id());
        var update = object("schemaVersion", constant("1.0"), "runId", id(), "state", jsonObject(), "artifacts", array(artifact(), 128),
                "entities", array(object("namespace", id(), "entityType", id(), "entityId", id()), 2000));
        var terminal = object("schemaVersion", constant("1.0"), "outcome", enumeration("PARTIAL", "FAILED", "CANCELLED"), "reasonCode", id(),
                "artifacts", array(artifact(), 128), "requirementResults", array(requirement, 2000));
        var finalization = object("schemaVersion", constant("1.0"), "outcome", enumeration("COMPLETE", "PARTIAL", "REJECTED"),
                "artifacts", array(artifact(), 128), "requirementResults", array(requirement, 2000), "reasons", array(id(), 128));
        return Map.of("taskAssessment", document(assessment), "toolResult", document(tool), "taskUpdate", document(update),
                "terminalDecision", document(terminal), "finalizationResult", document(finalization),
                "validatedProposal", document(object("schemaId", id(), "schemaVersion", id(), "payload", jsonObject())));
    }
}
