package io.nebula.ai.agent.tool;

/** 工具执行模式；写工具必须显式选择受控写契约。 */
public enum ExecutionMode {
    READ_ONLY,
    CONTROLLED_WRITE
}
