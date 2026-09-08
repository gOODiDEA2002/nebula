package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.model.RequirementResult;

import java.util.List;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 执行值类型的不变量；不判断业务事实或任务是否完成。 */
public final class ExecutionValues {
    public static final Set<String> FAILURES = Set.of("FAILED", "DENIED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED");

    private ExecutionValues() { }

    public static String oneOf(String value, String... allowed) {
        if (value == null || !List.of(allowed).contains(value)) throw invalid("ENUM");
        return value;
    }

    public static String resultStatus(String value) {
        return oneOf(value, "OK", "EMPTY", "PARTIAL", "DENIED", "SCOPE_REJECTED", "FAILED", "TIMED_OUT", "CANCELLED");
    }

    public static List<Artifact> checkedArtifacts(List<Artifact> values) {
        values = List.copyOf(values);
        uniqueIds(values.stream().map(Artifact::artifactId).toList(), 128);
        return values;
    }

    public static List<RequirementResult> checkedRequirements(List<RequirementResult> values) {
        values = List.copyOf(values);
        if (values.size() > 2000 || values.stream()
                .map(value -> List.of(value.requirementId(), value.subjectRef() == null ? "" : value.subjectRef()))
                .distinct().count() != values.size()) throw invalid("REQUIREMENTS");
        return values;
    }
}
