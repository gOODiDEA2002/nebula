package io.nebula.ai.spring.mcp;

/** MCP 客户端稳定错误码（NB-07）；进入来源观测与工具错误，不含远端原文。 */
public final class McpErrorCodes {

    /** 服务器未在装配期获准，禁止建立任何连接。 */
    public static final String SERVER_NOT_APPROVED = "MCP_SERVER_NOT_APPROVED";
    /** 工具未显式登记，或登记后未通过目录冻结校验，禁止调用。 */
    public static final String TOOL_NOT_REGISTERED = "MCP_TOOL_NOT_REGISTERED";
    /** 远端工具缺失：目录冻结时远端未声明该工具。 */
    public static final String TOOL_ABSENT = "MCP_TOOL_ABSENT";
    /** 远端 schema 与登记固定的 schema 不一致。 */
    public static final String SCHEMA_MISMATCH = "MCP_REMOTE_SCHEMA_MISMATCH";
    /** 尚未连接，目录未冻结。 */
    public static final String NOT_CONNECTED = "MCP_CLIENT_NOT_CONNECTED";
    /** 客户端已关闭；关闭后的调用必须明确失败。 */
    public static final String CLOSED = "MCP_CLIENT_CLOSED";
    /** 连接或初始化失败。 */
    public static final String CONNECT_FAILED = "MCP_CONNECT_FAILED";
    /** 远端调用失败（传输、超时、协议错误）。 */
    public static final String REMOTE_CALL_FAILED = "MCP_REMOTE_CALL_FAILED";
    /** 远端明确回报工具错误。 */
    public static final String REMOTE_TOOL_ERROR = "MCP_REMOTE_TOOL_ERROR";
    /** 映射器未产出可用视图。 */
    public static final String MAPPING_FAILED = "MCP_MAPPING_FAILED";
    /** 首版不登记资源能力，资源读取一律显式拒绝。 */
    public static final String RESOURCE_NOT_SUPPORTED = "MCP_RESOURCE_NOT_SUPPORTED";
    /** 登记内容非法。 */
    public static final String INVALID_REGISTRATION = "INVALID_MCP_REGISTRATION";

    private McpErrorCodes() {
    }
}
