package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.schema.ProtocolJson;

/** 调用绑定必须显式给定完整结果和模型回复的 UTF-8 上限，无无限默认值。 */
public record ToolResultLimits(int resultBytes, int modelBytes) {
    public ToolResultLimits {
        if (resultBytes < 1 || resultBytes > ProtocolJson.MAX_ENVELOPE_BYTES
                || modelBytes < 1 || modelBytes > resultBytes) {
            throw new IllegalArgumentException("INVALID_TOOL_RESULT_LIMITS");
        }
    }
}
