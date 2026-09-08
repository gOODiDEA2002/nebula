package io.nebula.ai.agent.model;

import static io.nebula.ai.agent.internal.ProtocolValues.ids;

/** 读取与收尾使用的原版本集合；不能套用最新策略解释旧状态。 */
public record TaskPolicyVersion(String taskDefinitionId, String taskDefinitionVersion, String catalogRevision,
                                String stateSchemaVersion, String artifactSchemaVersion, String projectionPolicyVersion) {
    public TaskPolicyVersion {
        ids(taskDefinitionId, taskDefinitionVersion, catalogRevision, stateSchemaVersion, artifactSchemaVersion, projectionPolicyVersion);
    }
}
