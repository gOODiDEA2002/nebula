package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.RecoveryDecision;
import io.nebula.ai.agent.model.RecoveryView;

/** 按原版本校验既存状态和制品并判断最小成果；不调用外部服务或生成新事实。 */
@FunctionalInterface
public interface AgentRecoveryPolicy {
    RecoveryDecision finish(RecoveryView original);
}
