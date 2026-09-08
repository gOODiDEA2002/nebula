package io.nebula.ai.spring.mcp;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.Objects;
import java.util.Set;

/**
 * 首版 MCP 客户端的反向请求策略：不声明 sampling/elicitation/roots，不注册反向自动回调，
 * 服务端发起的反向请求一律以 METHOD_NOT_FOUND 明确拒绝，只回显请求 id，不回显参数。
 * 协议保活 ping 由 SDK 会话处理，不属于反向请求。
 */
public final class McpReverseRequestPolicy {
    public static final String REJECTION_CODE = "MCP_REVERSE_REQUEST_UNSUPPORTED";
    /** 协议中由服务端发起、依赖客户端能力声明的请求方法。 */
    public static final Set<String> REVERSE_REQUEST_METHODS = Set.of(
            McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, McpSchema.METHOD_ELICITATION_CREATE, McpSchema.METHOD_ROOTS_LIST);

    private McpReverseRequestPolicy() { }

    /** 初始化握手声明的客户端能力：全部为空，服务端据此不得发起反向请求。 */
    public static McpSchema.ClientCapabilities clientCapabilities() {
        return McpSchema.ClientCapabilities.builder().build();
    }

    public static boolean isReverseRequest(String method) {
        return method != null && REVERSE_REQUEST_METHODS.contains(method);
    }

    /** 对服务端请求生成拒绝响应；不携带 data，不回显 params。 */
    public static McpSchema.JSONRPCResponse reject(McpSchema.JSONRPCRequest request) {
        Objects.requireNonNull(request);
        return McpSchema.JSONRPCResponse.error(request.id(),
                new McpSchema.JSONRPCResponse.JSONRPCError(McpSchema.ErrorCodes.METHOD_NOT_FOUND, REJECTION_CODE));
    }
}
