package io.nebula.ai.agent.model;

import java.util.List;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record RequirementGap(String requirementId, String code, String kind, boolean blocking, List<String> allowedRemedies) {
    public RequirementGap {
        ids(requirementId, code); kind = oneOf(kind, "INPUT", "OUTPUT", "EXECUTION");
        allowedRemedies = uniqueIds(allowedRemedies, 128);
    }
}
