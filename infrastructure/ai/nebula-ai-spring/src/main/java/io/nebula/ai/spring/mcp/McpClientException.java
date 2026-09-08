package io.nebula.ai.spring.mcp;

import java.util.Objects;

/**
 * MCP 客户端的显式拒绝与失败信号（NB-07）。
 * <p>
 * 只携带稳定错误码，不携带远端原文、参数与凭证；失败必须以异常表达，不得退化成空结果。
 */
public class McpClientException extends RuntimeException {

    private final String code;

    public McpClientException(String code) {
        super(code);
        this.code = Objects.requireNonNull(code);
    }

    public McpClientException(String code, Throwable cause) {
        // 只保留错误码作为消息；远端异常原文可能含参数或凭证，仅保留为 cause 供框架内部诊断。
        super(code, cause);
        this.code = Objects.requireNonNull(code);
    }

    public String code() {
        return code;
    }
}
