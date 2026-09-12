package io.nebula.ai.agent.tool;

/** 注册的计划器、来源映射或投影器主动拒绝；只使用固定原因码，不传递输入或第三方异常正文。 */
public final class ToolContractRejectedException extends IllegalArgumentException {
    private final boolean retryable;

    public ToolContractRejectedException(String reasonCode, boolean retryable) {
        super(requireCode(reasonCode));
        this.retryable = retryable;
    }

    public String reasonCode() { return getMessage(); }
    public boolean retryable() { return retryable; }

    private static String requireCode(String code) {
        if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,127}")) throw new IllegalArgumentException("INVALID_TOOL_CONTRACT_REASON");
        return code;
    }
}
