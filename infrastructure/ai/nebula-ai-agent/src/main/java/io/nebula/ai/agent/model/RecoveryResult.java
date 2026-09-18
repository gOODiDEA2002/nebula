package io.nebula.ai.agent.model;

import io.nebula.ai.agent.event.EventPosition;
import java.util.Objects;
import java.util.Set;
import static io.nebula.ai.agent.internal.ProtocolValues.*;

public record RecoveryResult(String schemaVersion, Outcome outcome, String runId, long observedRevision, AgentRunSnapshot committed) {
    public enum Outcome { FINALIZED, NOOP, CONFLICT }
    public RecoveryResult {
        if (!Set.of("1.0", "2.0").contains(schemaVersion)) throw invalid("RECOVERY_VERSION");
        Objects.requireNonNull(outcome); id(runId);
        if (observedRevision < 0 || observedRevision > EventPosition.MAX_REVISION
                || (outcome == Outcome.FINALIZED) != (committed != null)) throw new IllegalArgumentException("INVALID_RECOVERY_RESULT");
        if (committed != null && (!schemaVersion.equals(committed.schemaVersion()) || !committed.runId().equals(runId) || committed.revision() != observedRevision
                || !Set.of("PARTIAL", "FAILED").contains(committed.status()) || committed.reasonCode() == null)) {
            throw new IllegalArgumentException("INVALID_RECOVERY_RESULT");
        }
    }
}
