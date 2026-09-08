package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentRunResult;

public interface AgentRuntime {
    AgentRunResult execute(AgentRunRequest request, AgentExecutionContext context);
}
