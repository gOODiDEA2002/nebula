package io.nebula.ai.agent.tool;

/** 连完整失败覆盖也装不下时终止本轮；不得裁掉主体或发送超限模型回复。 */
public final class ToolResultLimitException extends IllegalStateException {
    public ToolResultLimitException() { super("TOOL_RESPONSE_LIMIT"); }
}
