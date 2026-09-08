package io.nebula.ai.spring.mcp;

/**
 * MCP 服务器授权令牌的解析入口（NB-07）。
 * <p>
 * 令牌由应用凭证提供者解析，框架只在传输层请求头使用一次，禁止进入工具参数、事件载荷与普通日志。
 */
@FunctionalInterface
public interface McpCredentialProvider {

    /** 不附带凭证时返回 {@code null}；返回值只允许出现在 HTTP 授权头。 */
    String authorization(String serverId);

    /** 显式无凭证的提供者；用于本地或匿名服务器。 */
    static McpCredentialProvider none() {
        return serverId -> null;
    }
}
