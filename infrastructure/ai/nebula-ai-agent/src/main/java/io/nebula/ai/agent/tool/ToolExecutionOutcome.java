package io.nebula.ai.agent.tool;

import java.util.Objects;

/** 工具响应与独立效果引用的组合；只读工具的 effect 为 null。 */
public record ToolExecutionOutcome(AgentToolResult result, ToolEffectReference effect) {
    public ToolExecutionOutcome { Objects.requireNonNull(result); }
    public static ToolExecutionOutcome readOnly(AgentToolResult result) { return new ToolExecutionOutcome(result, null); }
}
