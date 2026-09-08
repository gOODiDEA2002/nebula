package io.nebula.ai.agent.model;

import io.nebula.ai.agent.artifact.Artifact;
import java.util.List;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record TerminalDecision(String schemaVersion, String outcome, String reasonCode, List<Artifact> artifacts,
                               List<RequirementResult> requirementResults) {
    public TerminalDecision {
        version(schemaVersion); outcome = oneOf(outcome, "PARTIAL", "FAILED", "CANCELLED"); id(reasonCode);
        artifacts = checkedArtifacts(artifacts); requirementResults = checkedRequirements(requirementResults);
        if (outcome.equals("PARTIAL") && artifacts.isEmpty()) throw invalid("ARTIFACT_REQUIRED");
    }
}
