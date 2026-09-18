package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.tool.ToolCallPlan;
import io.nebula.ai.agent.tool.ToolPlanner;

import java.util.List;
import java.util.Map;

/** 只固定受信主体与应用给出的写授权，不进行 I/O。 */
public final class DocumentMaintenancePlanner implements ToolPlanner {
    private final String toolId;
    public DocumentMaintenancePlanner(String toolId) { this.toolId = toolId; }

    @Override public ToolCallPlan plan(AgentRunView run, Map<String, Object> arguments, AgentExecutionContext context) {
        boolean write = DocumentMaintenanceToolCatalog.REPLACE.equals(toolId);
        String subject = DocumentMaintenanceToolCatalog.SEARCH.equals(toolId)
                ? "atlas-release-catalog" : String.valueOf(arguments.get("path"));
        boolean fixedTarget = DocumentMaintenanceToolCatalog.SEARCH.equals(toolId)
                || io.nebula.examples.agent.support.ExampleWorkspace.DOCUMENT.equals(subject);
        boolean authorized = !write || ("apply".equals(run.input().get("mode"))
                && Boolean.TRUE.equals(run.input().get("explicitModification")));
        return new ToolCallPlan(List.of(subject), new ExecutionBudget.Cost(0, 0, 0), fixedTarget && authorized);
    }
}
