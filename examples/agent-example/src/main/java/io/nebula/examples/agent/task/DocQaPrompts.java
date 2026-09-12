package io.nebula.examples.agent.task;

import io.nebula.ai.agent.api.AgentPromptFactory;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.TaskAssessment;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.core.model.ChatMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提示词工厂：把「当前这一轮要模型做什么」翻译成消息，由应用负责。
 *
 * <p>框架附加已获准的工具目录与工具/修复历史。示例档案显式配置 0，保留完整历史；
 * 若接入方启用折叠，提示词仍须投影当前所需的已接受事实和引用，不能依赖旧工具正文。
 * 这里仅放当前任务字段，配合只取证一轮的确定性假模型。</p>
 */
public final class DocQaPrompts implements AgentPromptFactory {
    @Override
    public List<ChatMessage> messages(AgentRunView run, TaskAssessment assessment) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("question", String.valueOf(run.input().get("question")));
        task.put("collection", String.valueOf(run.input().get("collection")));
        task.put("documentRef", String.valueOf(run.input().get("documentRef")));
        task.put("phase", assessment.phase());
        return List.of(
                ChatMessage.system("只能依据已登记工具返回的证据回答，没有证据时不要作答。"),
                ChatMessage.user(ProtocolJson.write(task)));
    }
}
