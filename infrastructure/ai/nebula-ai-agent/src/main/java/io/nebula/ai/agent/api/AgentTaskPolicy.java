package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.AgentToolResult;

/** 业务策略只做确定性判断；取证和模型调用必须交回 Runtime。 */
public interface AgentTaskPolicy {
    TaskAssessment assess(AgentRunView run);
    TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result);
    FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal);
    TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason);
}
