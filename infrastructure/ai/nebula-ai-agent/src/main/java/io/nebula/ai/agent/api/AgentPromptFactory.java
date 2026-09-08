package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.TaskAssessment;
import io.nebula.ai.core.model.ChatMessage;
import java.util.List;

/** 仅构造业务白名单的当前输入；Runtime 另行保留完整工具调用/响应历史。 */
@FunctionalInterface
public interface AgentPromptFactory {
    List<ChatMessage> messages(AgentRunView run, TaskAssessment assessment);
}
