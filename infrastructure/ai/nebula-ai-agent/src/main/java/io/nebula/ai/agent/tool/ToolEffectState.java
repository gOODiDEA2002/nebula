package io.nebula.ai.agent.tool;

/** 独立于运行终态的受控写效果状态。 */
public enum ToolEffectState {
    PREPARED,
    NOT_APPLIED,
    APPLIED,
    VERIFIED,
    UNKNOWN
}
