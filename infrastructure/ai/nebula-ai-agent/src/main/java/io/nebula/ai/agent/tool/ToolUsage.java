package io.nebula.ai.agent.tool;



import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record ToolUsage(int remoteRequests, int modelCalls, long chargedTokens, int estimatedAttempts) {
    public ToolUsage {
        if (remoteRequests < 0 || modelCalls < 0 || chargedTokens < 0 || estimatedAttempts < 0 || estimatedAttempts > modelCalls
                || modelCalls == 0 && chargedTokens != 0) throw invalid("USAGE");
    }
}
