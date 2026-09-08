package io.nebula.ai.rag.evidence;

import java.util.List;
import java.util.Objects;

public record RagEvidenceRoute(List<RagEvidence> records, RetrievalTrace trace) {
    public RagEvidenceRoute {
        records = List.copyOf(records);
        Objects.requireNonNull(trace);
        if (records.size() != trace.retainedCount()) throw new IllegalArgumentException("INVALID_ROUTE_COUNT");
    }
}
