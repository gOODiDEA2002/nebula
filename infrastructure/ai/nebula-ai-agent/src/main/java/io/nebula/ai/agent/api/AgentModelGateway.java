package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;

/** 每次实际发送前调用 context.modelPermit().start()；禁止适配器隐藏重试。 */
@FunctionalInterface
public interface AgentModelGateway {
    ChatResponse nextTurn(ChatRequest request, AgentExecutionContext context) throws Exception;
}
