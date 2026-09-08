package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunView;
import java.util.Map;

/** 纯本地预检；此阶段不得执行外部请求，缺少范围能力应返回拒绝计划。 */
@FunctionalInterface
public interface ToolPlanner {
    ToolCallPlan plan(AgentRunView run, Map<String, Object> arguments, AgentExecutionContext context);
}
