package io.nebula.ai.agent.api;

import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.model.*;

/** 应用存储负责授权和数据库时间；过期 AND/CAS、快照与事件必须在同一事务提交。 */
public interface AgentRecoveryStore {
    RecoveryView loadForRecovery(String runId, AgentExecutionContext context);
    boolean commitExpired(RecoveryView expected, RecoveryDecision decision, AgentEvent event, AgentExecutionContext context);
    AgentEvent committedEvent(String runId, AgentExecutionContext context);
}
