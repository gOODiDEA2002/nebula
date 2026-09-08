package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentRecoveryPolicy;
import io.nebula.ai.agent.api.AgentRecoveryPolicyResolver;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.model.RecoveryDecision;
import io.nebula.ai.agent.model.TaskPolicyVersion;
import io.nebula.examples.agent.task.DocQaTask;

import java.util.Optional;

/**
 * 端口六：AgentRecoveryPolicyResolver —— 应用负责「按当年那版策略判断这次残局还剩什么」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>只按快照里记录的**原策略版本**解析。找不到原版本就返回 {@code Optional.empty()}，
 *       框架会记为 {@code FAILED/POLICY_VERSION_UNAVAILABLE}；用最新策略顶替是明确禁止的，
 *       那等于用今天的规则改写昨天的结论。</li>
 *   <li>恢复策略只做纯判断：读已存在的状态和制品，得出 PARTIAL 或 FAILED。
 *       不许调用模型、不许调用工具、不许生成新事实。</li>
 *   <li>只有确实留下了业务制品才可以判 PARTIAL。全是框架保留制品（{@code AGENT_} 前缀）时，
 *       框架会把 PARTIAL 强制降为 {@code FAILED/RECOVERY_ARTIFACT_REQUIRED}。</li>
 * </ul>
 * 本示例的判断很简单：存在业务 ANSWER 制品就算部分成果，否则判失败。
 */
public final class DocQaRecoveryPolicyResolver implements AgentRecoveryPolicyResolver {

    private static final AgentRecoveryPolicy POLICY = original -> {
        boolean hasBusinessArtifact = original.snapshot().artifacts().stream().anyMatch(artifact -> !RuntimeArtifacts.reserved(artifact));
        return hasBusinessArtifact
                ? new RecoveryDecision("PARTIAL", "RECOVERED_PARTIAL_ANSWER")
                : new RecoveryDecision("FAILED", "RUN_ABANDONED");
    };

    @Override
    public Optional<AgentRecoveryPolicy> resolve(TaskPolicyVersion version) {
        return DocQaTask.version().equals(version) ? Optional.of(POLICY) : Optional.empty();
    }
}
