package io.nebula.ai.spring.mcp;

import java.util.Map;
import java.util.Objects;

/**
 * 显式登记的远端工具（NB-07）。
 * <p>
 * 目录发现不会把远端工具自动暴露成可调用工具：只有在此登记、且远端 schema 与登记固定值一致的工具，
 * 才会进入冻结目录。远端 schema 与映射版本随登记固定，运行期目录变化不会改写本次运行的快照。
 *
 * @param toolId             本地工具标识，与目录描述符的 toolId 对应
 * @param remoteToolName     远端工具名
 * @param remoteInputSchema  登记时固定的远端入参 schema，冻结目录时逐字比对
 * @param mapper             已登记的结果映射器，纯文本结果只能由它解释
 */
public record McpToolRegistration(String toolId, String remoteToolName,
                                  Map<String, Object> remoteInputSchema, McpResultMapper mapper) {

    public McpToolRegistration {
        requireId(toolId);
        requireId(remoteToolName);
        Objects.requireNonNull(mapper, McpErrorCodes.INVALID_REGISTRATION);
        requireId(mapper.version());
        remoteInputSchema = Map.copyOf(Objects.requireNonNull(remoteInputSchema, McpErrorCodes.INVALID_REGISTRATION));
        if (remoteInputSchema.isEmpty()) throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
    }

    /** 映射版本；进入来源观测，运行期固定。 */
    public String mappingVersion() {
        return mapper.version();
    }

    static void requireId(String value) {
        if (value == null || value.isBlank() || value.length() > 128) {
            throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
        }
    }
}
