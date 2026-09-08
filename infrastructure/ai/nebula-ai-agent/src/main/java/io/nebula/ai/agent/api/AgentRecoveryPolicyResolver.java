package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.TaskPolicyVersion;
import java.util.Optional;

/** 缺少原版本时返回 empty；不得以最新策略替代。 */
@FunctionalInterface
public interface AgentRecoveryPolicyResolver {
    Optional<AgentRecoveryPolicy> resolve(TaskPolicyVersion version);
}
