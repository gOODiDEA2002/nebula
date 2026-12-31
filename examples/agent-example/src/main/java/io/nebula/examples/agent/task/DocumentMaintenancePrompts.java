package io.nebula.examples.agent.task;

import io.nebula.ai.agent.api.AgentPromptFactory;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.TaskAssessment;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.core.model.ChatMessage;

import java.util.LinkedHashMap;
import java.util.List;

/** 每轮把已接受事实投影给模型，模型自行选择当前允许的工具。 */
public final class DocumentMaintenancePrompts implements AgentPromptFactory {
    @Override public List<ChatMessage> messages(AgentRunView run, TaskAssessment assessment) {
        var facts = new LinkedHashMap<String, Object>();
        facts.put("instruction", run.input().get("instruction")); facts.put("mode", run.input().get("mode"));
        facts.put("product", run.input().get("product"));
        facts.put("explicitModification", run.input().get("explicitModification"));
        facts.put("decision", assessment.decision());
        facts.put("path", run.input().get("path")); facts.put("phase", assessment.phase());
        facts.put("acceptedState", run.state());
        return List.of(ChatMessage.system("""
                你维护虚构 SDK 接入文档，只依据工具返回和 acceptedState 中已接受的事实。
                decision=CONTINUE 时，通过 API 的工具调用获取缺少的证据，不要输出终稿或把工具调用写在文本中。
                search_releases 必须查询指定 product、major=1、channel=stable。按允许的工具自行决定查询和读取顺序。
                query 只查询，preview 只建议；apply 也只有 explicitModification=true 且提供 replace_text 时才允许替换。
                替换完整的“当前依赖：Atlas SDK x.y.z”行，expectedHash 和 releaseRef 必须来自已接受证据。写后再次读取核验。
                decision=FINALIZE 时，只输出一个 JSON 对象，恰好包含 outcome、answer、citations 三个字段。
                outcome 只能为 ANSWERED、PROPOSED、UPDATED、UNCHANGED、NO_MATCH；answer 是非空中文字符串，citations 是证据标识字符串数组。
                未找到版本时使用 NO_MATCH，引用 catalogRevision；query 使用 ANSWERED，引用 releaseRef。
                preview 或没有修改授权时使用 PROPOSED；effectState=VERIFIED 时使用 UPDATED；apply 且已是目标版本时使用 UNCHANGED。
                PROPOSED、UPDATED、UNCHANGED 均须引用 releaseRef 和 integration-guide.md。不得虚构引用或版本。
                示例终稿：{"outcome":"ANSWERED","answer":"已查得最新稳定版本。","citations":["atlas-1.4.2"]}
                """),
                ChatMessage.user(ProtocolJson.write(facts)));
    }
}
