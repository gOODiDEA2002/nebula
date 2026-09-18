package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.ToolProjection;
import io.nebula.ai.agent.tool.ToolResultProjector;

/** 示例数据均可返回模型，仍显式注册投影边界。 */
public final class IdentityToolProjector implements ToolResultProjector {
    private final DocumentFaults faults;
    public IdentityToolProjector(DocumentFaults faults) { this.faults = faults; }
    @Override public String version() { return DocumentMaintenanceToolCatalog.PROJECTION; }
    @Override public ToolProjection project(AgentToolResult result, AgentExecutionContext context) {
        faults.beforeProjection();
        return new ToolProjection(result.modelView(), result.artifacts(), result.coverage());
    }
}
