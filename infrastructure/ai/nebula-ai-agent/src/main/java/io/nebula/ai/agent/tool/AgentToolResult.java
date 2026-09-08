package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.schema.ProtocolJson;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record AgentToolResult(String schemaVersion, String runId, String invocationId, String toolId, String status,
                         Map<String, Object> modelView, List<Artifact> artifacts, ToolCoverage coverage, ToolUsage usage,
                         List<SourceTrace> sourceTrace, ToolError error) {
    public AgentToolResult {
        version(schemaVersion); ids(runId, invocationId, toolId); status = resultStatus(status);
        modelView = ProtocolJson.immutableObject(modelView);
        artifacts = checkedArtifacts(artifacts); sourceTrace = List.copyOf(sourceTrace);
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
        // NB-D03: 复用观测只能指向更早的调用，不能指向本次调用自身。
        if (sourceTrace.stream().anyMatch(t -> invocationId.equals(t.reusedFromInvocationId()))) throw invalid("TOOL_REUSE_SELF");
    }
}
