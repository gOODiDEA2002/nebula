package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.*;

import java.util.List;
import java.util.Map;

final class ToolResultFactory {
    private ToolResultFactory() { }

    static AgentToolResult ok(ToolInvocation call, String toolId, String binding, String source,
                              String subject, Map<String, Object> data, AgentExecutionContext context, boolean dispatched) {
        var used = context.toolPermit().usage();
        var usage = new ToolUsage(used.remoteRequests(), used.modelCalls(), used.chargedTokens(), used.estimatedAttempts());
        return new AgentToolResult("1.0", call.runId(), call.invocationId(), toolId, "OK", data, List.of(),
                new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage(subject, "FOUND", true, 1, "NONE", null))),
                usage, List.of(new SourceTrace("trace-" + call.invocationId(), source, binding, "PASSED", dispatched,
                "OK", 1, 0, "KNOWN", "2026-09-18", null, null)), null);
    }
}
