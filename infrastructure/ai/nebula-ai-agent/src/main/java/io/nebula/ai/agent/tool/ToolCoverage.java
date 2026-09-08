package io.nebula.ai.agent.tool;

import java.util.List;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record ToolCoverage(int requested, int returned, int modelReturned, boolean complete, String reason, List<SubjectCoverage> subjects) {
    public ToolCoverage {
        id(reason); subjects = List.copyOf(subjects); uniqueIds(subjects.stream().map(SubjectCoverage::subjectRef).toList(), 2000);
        if (requested < 1 || requested != subjects.size() || returned < 0 || modelReturned < 0 || modelReturned > returned) throw invalid("COVERAGE_COUNT");
        long sum = subjects.stream().mapToLong(SubjectCoverage::returned).sum();
        if (sum != returned || complete != reason.equals("NONE")) throw invalid("COVERAGE_TOTAL");
        if (complete && (returned != modelReturned || subjects.stream().anyMatch(s -> !s.complete()))) throw invalid("COVERAGE_COMPLETE");
    }
}
