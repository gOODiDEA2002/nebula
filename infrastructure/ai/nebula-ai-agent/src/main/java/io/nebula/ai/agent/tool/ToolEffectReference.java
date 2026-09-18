package io.nebula.ai.agent.tool;

/** 可写入运行快照的效果引用；它是已持久事实的摘要，不承载业务工具响应。 */
public record ToolEffectReference(String schemaVersion, String ownerDigest, String operationId, String runId, String toolId,
                                  String targetRef, String inputDigest, String beforeHash,
                                  String intendedAfterHash, String observedHash, ToolEffectState state,
                                  long revision, String updatedAt, String reasonCode) {
    public ToolEffectReference {
        new ToolEffectRecord(schemaVersion, ownerDigest, operationId, runId, toolId, targetRef, inputDigest, beforeHash,
                intendedAfterHash, observedHash, state, revision, updatedAt, reasonCode);
    }
}
