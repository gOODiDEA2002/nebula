package io.nebula.ai.agent.model;

import java.util.Objects;
import java.util.Set;

/** 只允许返回已确认的终态快照；活跃冲突和存储故障使用明确异常，不伪造完成结果。 */
public record AgentRunResult(AgentRunSnapshot snapshot, boolean reused) {
    public AgentRunResult {
        Objects.requireNonNull(snapshot);
        if (Set.of("CREATED", "RUNNING").contains(snapshot.status())) throw new IllegalArgumentException("RUN_NOT_TERMINAL");
    }
}
