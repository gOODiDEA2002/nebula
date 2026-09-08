package io.nebula.ai.spring.mcp;

import io.modelcontextprotocol.spec.McpSchema;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 单次连接冻结的远端目录（NB-07）。
 * <p>
 * 只包含显式登记、且远端 schema 与登记固定值逐字一致的工具。冻结之后运行期的远端目录变化
 * （新增、下线、schema 改动）都不会改写本快照，避免模型在同一次运行中看到不同的工具集合。
 */
public final class McpDirectorySnapshot {

    private final String serverId;
    private final String revision;
    private final Map<String, McpToolRegistration> exposed;
    private final Map<String, String> rejected;

    private McpDirectorySnapshot(String serverId, String revision,
                                 Map<String, McpToolRegistration> exposed, Map<String, String> rejected) {
        this.serverId = serverId;
        this.revision = revision;
        this.exposed = Collections.unmodifiableMap(exposed);
        this.rejected = Collections.unmodifiableMap(rejected);
    }

    /**
     * 冻结目录：远端声明的工具只有命中登记且 schema 一致才暴露，其余一律记为拒绝原因。
     * 远端多出来的工具不会出现在快照里，也就不可能被调用。
     */
    static McpDirectorySnapshot freeze(McpServerRegistration registration, List<McpSchema.Tool> remoteTools) {
        Objects.requireNonNull(registration);
        Map<String, McpSchema.Tool> remote = new LinkedHashMap<>();
        for (McpSchema.Tool tool : remoteTools) remote.putIfAbsent(tool.name(), tool);
        Map<String, McpToolRegistration> exposed = new LinkedHashMap<>();
        Map<String, String> rejected = new LinkedHashMap<>();
        for (McpToolRegistration tool : registration.tools()) {
            McpSchema.Tool declared = remote.get(tool.remoteToolName());
            if (declared == null) {
                rejected.put(tool.toolId(), McpErrorCodes.TOOL_ABSENT);
            } else if (!tool.remoteInputSchema().equals(declared.inputSchema())) {
                rejected.put(tool.toolId(), McpErrorCodes.SCHEMA_MISMATCH);
            } else {
                exposed.put(tool.toolId(), tool);
            }
        }
        return new McpDirectorySnapshot(registration.serverId(), revision(registration.serverId(), exposed), exposed, rejected);
    }

    /** 目录版本：由服务器标识与已暴露工具的映射版本派生，内容不变则版本不变。 */
    private static String revision(String serverId, Map<String, McpToolRegistration> exposed) {
        StringBuilder material = new StringBuilder(serverId);
        exposed.values().stream()
                .map(tool -> tool.toolId() + '|' + tool.remoteToolName() + '|' + tool.mappingVersion())
                .sorted()
                .forEach(entry -> material.append('\n').append(entry));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(serverId).append('-');
            for (int index = 0; index < 8; index++) hex.append(String.format("%02x", digest[index]));
            return hex.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    public String serverId() {
        return serverId;
    }

    public String revision() {
        return revision;
    }

    /** 已暴露工具的 toolId 集合；顺序与登记一致。 */
    public List<String> exposedToolIds() {
        return List.copyOf(exposed.keySet());
    }

    /** 被拒绝的登记工具与原因；用于装配期诊断，不进入模型视图。 */
    public Map<String, String> rejected() {
        return rejected;
    }

    public boolean exposes(String toolId) {
        return exposed.containsKey(toolId);
    }

    McpToolRegistration tool(String toolId) {
        McpToolRegistration tool = exposed.get(toolId);
        if (tool == null) throw new McpClientException(McpErrorCodes.TOOL_NOT_REGISTERED);
        return tool;
    }
}
