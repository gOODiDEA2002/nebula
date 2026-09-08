package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.*;
import java.util.Optional;

/** 持久化端口：每个方法重新验证受信身份；begin/commit 的全部镜像在同一事务中保存。 */
public interface AgentRunStore {
    BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initialSnapshot, AgentExecutionContext context);
    CommitResult commit(String runId, long expectedRevision, AgentRunSnapshot snapshot, AgentExecutionContext context);
    Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context);
}
