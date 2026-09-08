package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;

/** 应用必须提供版本化的深层白名单映射，没有原始结果直通的默认实现。 */
public interface ToolResultProjector {
    String version();
    ToolProjection project(AgentToolResult result, AgentExecutionContext context);
}
