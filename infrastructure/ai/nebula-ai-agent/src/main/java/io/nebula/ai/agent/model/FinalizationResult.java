package io.nebula.ai.agent.model;

import io.nebula.ai.agent.artifact.Artifact;
import java.util.List;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record FinalizationResult(String schemaVersion, String outcome, List<Artifact> artifacts,
                                 List<RequirementResult> requirementResults, List<String> reasons) {
    public FinalizationResult {
        version(schemaVersion); outcome = oneOf(outcome, "COMPLETE", "PARTIAL", "REJECTED"); artifacts = checkedArtifacts(artifacts);
        requirementResults = checkedRequirements(requirementResults); reasons = uniqueIds(reasons, 128);
        if (outcome.equals("REJECTED") && (reasons.isEmpty() || !artifacts.isEmpty())) throw invalid("FINALIZATION_REJECTION");
        if (!outcome.equals("REJECTED") && artifacts.isEmpty()) throw invalid("ARTIFACT_REQUIRED");
    }
}
