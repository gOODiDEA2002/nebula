package io.nebula.ai.agent.model;

/** 存储确认失败不进入模型修复或第二次业务终结。 */
public final class AgentStorageException extends IllegalStateException {
    public AgentStorageException(String code) { super(code); }
    public AgentStorageException(String code, Throwable cause) { super(code, cause); }
}
