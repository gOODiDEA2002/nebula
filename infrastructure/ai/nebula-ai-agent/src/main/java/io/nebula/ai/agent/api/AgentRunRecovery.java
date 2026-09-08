package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.RecoveryResult;

/** 确定性结束已过期运行，不接管租约或重放模型、工具。 */
public interface AgentRunRecovery {
    RecoveryResult markExpired(String runId, long expectedRevision, AgentExecutionContext context);
}
