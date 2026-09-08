package io.nebula.ai.agent.event;

import java.util.Objects;
import java.util.Set;
import static io.nebula.ai.agent.event.EventPosition.*;

/** 版本化事件；持久事件只能引用已确认的快照位置。 */
public record AgentEvent(String schemaVersion, String runId, long revision, long sequence,
                    Kind type, String status, String code, String snapshotRef) {
    public enum Kind { HINT, SNAPSHOT_COMMITTED }

    public AgentEvent {
        if (!"1.0".equals(schemaVersion)) throw new IllegalArgumentException("UNSUPPORTED_EVENT_VERSION");
        requireId(runId); Objects.requireNonNull(type);
        if (revision < 0 || revision > MAX_REVISION || sequence < 1 || sequence > MAX_SEQUENCE) {
            throw new IllegalArgumentException("INVALID_EVENT_POSITION");
        }
        long base = revision * SEQUENCE_BLOCK;
        if (type == Kind.HINT) {
            if (sequence <= base || sequence >= base + SEQUENCE_BLOCK) throw new IllegalArgumentException("INVALID_EVENT_POSITION");
            requireId(code);
            if (status != null || snapshotRef != null) throw new IllegalArgumentException("INVALID_HINT");
        } else {
            if (revision < 1 || sequence != base || status == null || !Set.of("RUNNING", "CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(status)
                    || code != null || !(runId + ":" + revision).equals(snapshotRef)) throw new IllegalArgumentException("INVALID_COMMIT_EVENT");
        }
    }
    public java.util.Map<String, Object> wire() {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("schemaVersion", schemaVersion); fields.put("runId", runId); fields.put("revision", revision);
        fields.put("sequence", sequence); fields.put("type", type.name());
        if (status != null) fields.put("status", status);
        if (code != null) fields.put("code", code);
        if (snapshotRef != null) fields.put("snapshotRef", snapshotRef);
        return java.util.Map.copyOf(fields);
    }
    static void requireId(String value) {
        if (value == null || value.isBlank() || value.length() > 128) throw new IllegalArgumentException("INVALID_EVENT_ID");
    }
}
