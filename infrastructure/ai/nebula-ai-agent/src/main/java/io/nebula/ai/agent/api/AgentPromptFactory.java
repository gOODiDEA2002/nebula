package io.nebula.ai.agent.api;

import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.TaskAssessment;
import io.nebula.ai.core.model.ChatMessage;
import java.util.List;

/**
 * 构造业务白名单的当前输入。Runtime 默认保留完整工具/修复历史；模型档案启用历史折叠时，
 * 仅最近指定数量的完整轮次保留原文。接入方必须持续投影当前任务所需的已接受事实和引用，
 * 不应依赖旧工具正文仍在模型上下文中，也不能仅凭持久制品存在就省略必要事实。
 */
@FunctionalInterface
public interface AgentPromptFactory {
    List<ChatMessage> messages(AgentRunView run, TaskAssessment assessment);
}
