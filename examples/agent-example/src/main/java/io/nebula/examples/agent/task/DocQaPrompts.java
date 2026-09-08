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
 * <p>框架只负责把已获准的工具目录、上一轮工具结果附加到请求上；提示词本身的措辞、
 * 要放哪些业务字段、要不要带历史，都是应用的决定。这里刻意只放结构化的一小段 JSON，
 * 便于示例中的确定性假模型解析。</p>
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
