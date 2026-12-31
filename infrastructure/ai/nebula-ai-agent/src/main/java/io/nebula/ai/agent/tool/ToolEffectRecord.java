package io.nebula.ai.agent.tool;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import io.nebula.ai.agent.event.EventPosition;

import static io.nebula.ai.agent.internal.ProtocolValues.ids;

/** 受控写的持久事实；revision 用于 store 的比较交换。 */
public record ToolEffectRecord(String schemaVersion, String ownerDigest, String operationId, String runId, String toolId,
                               String targetRef, String inputDigest, String beforeHash,
                               String intendedAfterHash, String observedHash, ToolEffectState state,
                               long revision, String updatedAt, String reasonCode) {
    private static final Map<ToolEffectState, Set<ToolEffectState>> TRANSITIONS = Map.of(
            ToolEffectState.PREPARED, Set.of(ToolEffectState.NOT_APPLIED, ToolEffectState.APPLIED, ToolEffectState.UNKNOWN),
            ToolEffectState.NOT_APPLIED, Set.of(),
            ToolEffectState.APPLIED, Set.of(ToolEffectState.VERIFIED, ToolEffectState.UNKNOWN),
            ToolEffectState.VERIFIED, Set.of(),
            ToolEffectState.UNKNOWN, Set.of(ToolEffectState.NOT_APPLIED, ToolEffectState.APPLIED, ToolEffectState.VERIFIED));

    public ToolEffectRecord {
        if (!"2.0".equals(schemaVersion)) throw new IllegalArgumentException("INVALID_EFFECT_VERSION");
        ToolEffectIntent.requireHash(ownerDigest); ids(operationId, runId, toolId, targetRef);
        ToolEffectIntent.requireHash(inputDigest); ToolEffectIntent.requireHash(beforeHash);
        ToolEffectIntent.requireHash(intendedAfterHash);
        if (observedHash != null) ToolEffectIntent.requireHash(observedHash);
        Objects.requireNonNull(state);
        if (revision < 0 || revision > EventPosition.MAX_REVISION) throw new IllegalArgumentException("INVALID_EFFECT_REVISION");
        if (updatedAt == null || updatedAt.length() > 40 || !updatedAt.endsWith("Z")) {
            throw new IllegalArgumentException("INVALID_EFFECT_TIME");
        }
        Instant.parse(updatedAt);
        if (reasonCode != null && (reasonCode.isBlank() || reasonCode.length() > 128)) {
            throw new IllegalArgumentException("INVALID_EFFECT_REASON");
        }
        if (Set.of(ToolEffectState.APPLIED, ToolEffectState.VERIFIED).contains(state)
                && !intendedAfterHash.equals(observedHash)) {
            throw new IllegalArgumentException("INVALID_EFFECT_OBSERVATION");
        }
    }

    public ToolEffectRecord transition(ToolEffectState next, String nextObservedHash, String at, String reason) {
        if (!TRANSITIONS.get(state).contains(next)) throw new IllegalArgumentException("INVALID_EFFECT_TRANSITION");
        return new ToolEffectRecord(schemaVersion, ownerDigest, operationId, runId, toolId, targetRef, inputDigest,
                beforeHash, intendedAfterHash, nextObservedHash, next, revision + 1, at, reason);
    }

    public ToolEffectReference reference() {
        return new ToolEffectReference(schemaVersion, ownerDigest, operationId, runId, toolId, targetRef, inputDigest,
                beforeHash, intendedAfterHash, observedHash, state, revision, updatedAt, reasonCode);
    }
}
