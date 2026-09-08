package io.nebula.ai.agent.model;

import java.util.List;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record RequirementResult(String requirementId, String subjectRef, String kind, String status,
                                String reasonCode, List<String> evidenceRefs) {
    public RequirementResult {
        ids(requirementId, reasonCode); if (subjectRef != null) id(subjectRef);
        kind = oneOf(kind, "INPUT", "OUTPUT", "EXECUTION");
        status = oneOf(status, "MET", "UNMET", "UNKNOWN", "NOT_APPLICABLE"); evidenceRefs = uniqueIds(evidenceRefs, 2000);
    }
}
