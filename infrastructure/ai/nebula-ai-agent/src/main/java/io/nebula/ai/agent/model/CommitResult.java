package io.nebula.ai.agent.model;

import java.util.Objects;

public record CommitResult(Status status, AgentRunSnapshot snapshot) {
    public enum Status { COMMITTED, ALREADY_COMMITTED, CONFLICT }
    public CommitResult {
        Objects.requireNonNull(status);
        if (status != Status.CONFLICT && snapshot == null) throw new IllegalArgumentException("COMMIT_SNAPSHOT_REQUIRED");
    }
}
