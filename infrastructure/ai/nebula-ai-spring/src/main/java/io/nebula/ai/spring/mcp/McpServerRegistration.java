package io.nebula.ai.spring.mcp;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 显式登记且获准的 MCP 服务器（NB-07）。
 * <p>
 * 客户端只连接在此登记且 {@code approved=true} 的服务器；地址与授权由应用装配提供，不落在框架配置文件里。
 * 登记本身不等于任务受理：连接由应用在获准后显式发起。
 *
 * @param serverId       服务器标识，进入目录版本与诊断信息
 * @param endpoint       服务器基址（如 {@code http://127.0.0.1:8080}）
 * @param mcpPath        MCP 协议端点路径（如 {@code /mcp}）
 * @param approved       是否已获准；false 时任何连接尝试都被拒绝且零远端调用
 * @param connectTimeout 建连超时
 * @param requestTimeout 请求超时
 * @param tools          显式登记的远端工具
 */
public record McpServerRegistration(String serverId, URI endpoint, String mcpPath, boolean approved,
                                    Duration connectTimeout, Duration requestTimeout,
                                    List<McpToolRegistration> tools) {

    public McpServerRegistration {
        McpToolRegistration.requireId(serverId);
        // 服务器标识会拼进目录版本并作为来源版本进入观测，长度必须留出摘要位。
        if (serverId.length() > 64) throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
        Objects.requireNonNull(endpoint, McpErrorCodes.INVALID_REGISTRATION);
        McpToolRegistration.requireId(mcpPath);
        if (!mcpPath.startsWith("/")) throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
        requireTimeout(connectTimeout);
        requireTimeout(requestTimeout);
        tools = List.copyOf(Objects.requireNonNull(tools, McpErrorCodes.INVALID_REGISTRATION));
        Map<String, McpToolRegistration> byTool = new LinkedHashMap<>();
        Map<String, McpToolRegistration> byRemote = new LinkedHashMap<>();
        for (McpToolRegistration tool : tools) {
            if (byTool.putIfAbsent(tool.toolId(), tool) != null
                    || byRemote.putIfAbsent(tool.remoteToolName(), tool) != null) {
                throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
            }
        }
    }

    private static void requireTimeout(Duration value) {
        Objects.requireNonNull(value, McpErrorCodes.INVALID_REGISTRATION);
        if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
        }
    }
}
