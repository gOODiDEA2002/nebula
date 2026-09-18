package io.nebula.ai.agent.tool;

import java.util.List;
import java.util.Optional;

/** 受控写效果存储；实现必须持久化并提供严格 CAS。 */
public interface ToolEffectStore {
    ToolEffectPrepareResult prepare(ToolEffectOwnerKey owner, ToolEffectIntent intent);
    ToolEffectRecord compareAndSet(ToolEffectOwnerKey owner, ToolEffectRecord expected, ToolEffectRecord update);
    Optional<ToolEffectRecord> findByOperationId(ToolEffectOwnerKey owner, String operationId);
    List<ToolEffectRecord> findByRunId(ToolEffectOwnerKey owner, String runId);
}
