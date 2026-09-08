package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;

public interface AgentToolSource {
    ToolCatalogFragment discover();
    AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) throws Exception;
}
