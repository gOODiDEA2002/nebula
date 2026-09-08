package io.nebula.ai.agent.tool;

import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record SubjectCoverage(String subjectRef, String state, boolean complete, int returned, String reason, String nextCursor) {
    public SubjectCoverage {
        ids(subjectRef, reason); state = oneOf(state, "FOUND", "EMPTY", "FAILED", "DENIED", "DEFERRED", "SCOPE_REJECTED", "TIMED_OUT", "CANCELLED");
        if (returned < 0 || complete != reason.equals("NONE")) throw invalid("SUBJECT_COVERAGE");
        if (state.equals("EMPTY") && (!complete || returned != 0)) throw invalid("SUBJECT_EMPTY");
        if (state.equals("FOUND") && returned == 0) throw invalid("SUBJECT_FOUND");
        if (!Set.of("FOUND", "EMPTY").contains(state) && (complete || returned != 0)) throw invalid("SUBJECT_FAILURE");
        if (nextCursor != null) {
            id(nextCursor);
            if (complete || !reason.equals("PAGE_REMAINING") || !state.equals("FOUND")) throw invalid("CURSOR");
        }
        if (reason.equals("PAGE_REMAINING") && nextCursor == null) throw invalid("CURSOR");
    }
}
