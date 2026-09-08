package io.nebula.ai.agent.model;

import java.util.Objects;

public record BeginRunResult(Status status, AgentRunSnapshot snapshot) {
    public enum Status { CREATED, EXISTING }
    public BeginRunResult {
        Objects.requireNonNull(status); Objects.requireNonNull(snapshot);
        if (status == Status.CREATED && (snapshot.revision() != 0 || !snapshot.status().equals("CREATED"))) {
            throw new IllegalArgumentException("INVALID_BEGIN_RESULT");
        }
    }
}
