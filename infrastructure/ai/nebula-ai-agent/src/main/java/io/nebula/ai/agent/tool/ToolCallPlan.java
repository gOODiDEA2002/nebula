package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.budget.ExecutionBudget;
import java.util.List;
import java.util.Objects;
import static io.nebula.ai.agent.internal.ProtocolValues.uniqueIds;

/** 参数通过校验后，在分发前固定主体、范围准入与最坏调用成本。 */
public record ToolCallPlan(List<String> subjectRefs, ExecutionBudget.Cost cost, boolean scopeAllowed) {
    public ToolCallPlan {
        subjectRefs = uniqueIds(subjectRefs, 2000);
        if (subjectRefs.isEmpty()) throw new IllegalArgumentException("EMPTY_TOOL_SUBJECTS");
        Objects.requireNonNull(cost);
    }
}
