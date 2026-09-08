package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentTaskBinding;
import io.nebula.ai.agent.model.AgentRunSnapshot;

@FunctionalInterface
public interface AgentTaskResolver {
    AgentTaskBinding resolve(AgentRunRequest request, AgentExecutionContext context);

    /** 历史读取按原版本解析；应用有多版本目录时应覆盖此方法。 */
    default AgentTaskBinding resolveSnapshot(AgentRunSnapshot snapshot, AgentExecutionContext context) {
        var binding = resolve(snapshot.request(), context);
        if (!binding.version().equals(snapshot.policy())) throw new IllegalStateException("POLICY_VERSION_UNAVAILABLE");
        return binding;
    }
}
