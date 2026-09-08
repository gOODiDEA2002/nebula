package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.tool.ToolCallPlan;
import io.nebula.ai.agent.tool.ToolPlanner;

import java.util.List;
import java.util.Map;

/**
 * 派发前的纯本地预检：固定本次调用的数据主体、最坏成本，并判断数据范围是否获准。
 *
 * <p>这是应用负责的「数据授权边界」。本示例的规则是：一次运行只允许读取本次任务授权集合内的文档，
 * 集合外的请求返回 {@code scopeAllowed=false}。框架收到拒绝计划后，会在任何派发之前把这次调用
 * 判为 {@code SCOPE_REJECTED}，来源不会被调用，远端计数也不会增加。</p>
 *
 * <p>预检阶段禁止发起任何外部请求：缺少判断范围所需的信息时，应当返回拒绝计划，而不是先查再判。</p>
 */
public final class DocumentScopePlanner implements ToolPlanner {
    @Override
    public ToolCallPlan plan(AgentRunView run, Map<String, Object> arguments, AgentExecutionContext context) {
        String documentRef = String.valueOf(arguments.get("documentRef"));
        String collection = String.valueOf(run.input().get("collection"));
        boolean allowed = documentRef.startsWith(collection + "/");
        // 成本按最坏情况声明：一次远端请求、零次模型调用。
        return new ToolCallPlan(List.of(documentRef), new ExecutionBudget.Cost(1, 0, 0), allowed);
    }
}
