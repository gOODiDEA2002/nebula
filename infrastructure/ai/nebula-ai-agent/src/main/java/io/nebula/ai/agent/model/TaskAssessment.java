package io.nebula.ai.agent.model;

import io.nebula.ai.agent.artifact.Artifact;
import java.util.List;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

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
