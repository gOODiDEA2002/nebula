package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.model.AgentRunView;

@FunctionalInterface
public interface AgentToolPolicy {
    ToolDecision authorize(AgentRunView run, ResolvedTool tool, ToolInvocation invocation);
}
