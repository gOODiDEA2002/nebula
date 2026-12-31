package io.nebula.ai.agent.tool;

import java.time.Instant;

import static io.nebula.ai.agent.internal.ProtocolValues.ids;

/** 写派发前必须持久化的完整意图；operationId 由执行器生成。 */
public record ToolEffectIntent(String schemaVersion, String ownerDigest, String operationId, String runId, String toolId,
                               String targetRef, String inputDigest, String beforeHash,
                               String intendedAfterHash, String preparedAt) {
    public ToolEffectIntent {
        if (!"2.0".equals(schemaVersion)) throw new IllegalArgumentException("INVALID_EFFECT_VERSION");
        requireHash(ownerDigest); ids(operationId, runId, toolId, targetRef);
        requireHash(inputDigest); requireHash(beforeHash); requireHash(intendedAfterHash);
        if (preparedAt == null || preparedAt.length() > 40 || !preparedAt.endsWith("Z")) {
            throw new IllegalArgumentException("INVALID_EFFECT_TIME");
        }
        Instant.parse(preparedAt);
    }

    public ToolEffectRecord prepared() {
        return new ToolEffectRecord(schemaVersion, ownerDigest, operationId, runId, toolId, targetRef, inputDigest,
                beforeHash, intendedAfterHash, null, ToolEffectState.PREPARED, 0, preparedAt, null);
    }

    static void requireHash(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("INVALID_EFFECT_HASH");
    }
}
