package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;
import io.nebula.ai.core.model.ToolCall;
import io.nebula.examples.agent.task.DocQaTask;
import io.nebula.examples.agent.tool.DocumentLookup;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 端口二：AgentModelGateway —— 应用负责「怎么把一次模型请求真正发出去」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>紧邻真正发送之前调用 {@code context.modelPermit().start()}。排队、参数校验失败都不算一次远端尝试；
 *       漏调这一步会让预算账本少记一次模型调用，崩溃窗口内的成本上界就守不住。</li>
 *   <li>不得在网关内部隐藏重试。框架按「一次许可 = 一次发送」计量，网关自作主张重试会直接击穿预算。</li>
 *   <li>把传输层返回的用量原样填进 {@link ChatResponse.Usage}。填不出来就留 null，让框架按上界保守计费，
 *       绝不能编一个小数字。</li>
 * </ul>
 * 本示例是确定性假模型，完全在进程内计算，不连接任何外部服务：
 * 阶段为 GATHER 时返回一次 {@code doc_lookup} 工具调用，阶段为 ANSWER 时用工具回包里的
 * {@code data.excerpt} 组装最终提议。注意假模型只能看到投影后的 {@code modelView}，
 * 看不到原文 {@code fullText} —— 这正是「modelView 与 artifacts 分离」的可观测证据。
 */
public final class DeterministicModelGateway implements AgentModelGateway {

    /** 假模型输出的 usage 固定值，便于测试断言预算计量确实按收据结清。 */
    private static final int PROMPT_TOKENS = 40;
    private static final int COMPLETION_TOKENS = 20;

    private final AtomicInteger turns = new AtomicInteger();

    /** 已发送的模型轮次数，仅供示例测试断言。 */
    public int turns() {
        return turns.get();
    }

    @Override
    public ChatResponse nextTurn(ChatRequest request, AgentExecutionContext context) {
        // 必须紧贴实际发送：本示例的「发送」就是下面的本地计算。
        context.modelPermit().start();
        turns.incrementAndGet();

        Map<String, Object> task = task(request);
        String phase = String.valueOf(task.get("phase"));
        if (DocQaTask.PHASE_GATHER.equals(phase)) {
            return toolCall(String.valueOf(task.get("documentRef")));
        }
        return answer(request, String.valueOf(task.get("documentRef")));
    }

    /** 提示词工厂写入的任务描述固定是第一条 USER 消息；后续 USER 消息是框架追加的修复提示。 */
    private static Map<String, Object> task(ChatRequest request) {
        return request.getMessages().stream()
                .filter(message -> message.getRole() == ChatMessage.MessageRole.USER)
                .findFirst()
                .map(message -> ProtocolJson.readObject(message.getContent()))
                .orElseThrow(() -> new IllegalStateException("EXAMPLE_PROMPT_MISSING"));
    }

    private static ChatResponse toolCall(String documentRef) {
        String arguments = ProtocolJson.write(Map.of("documentRef", documentRef));
        return ChatResponse.builder()
                .content("")
                .model(DocQaTask.MODEL)
                .toolCalls(List.of(new ToolCall("call-1", DocumentLookup.WIRE_NAME, arguments)))
                .finishReason("tool_calls")
                .usage(new ChatResponse.Usage(PROMPT_TOKENS, COMPLETION_TOKENS, PROMPT_TOKENS + COMPLETION_TOKENS))
                .build();
    }

    private static ChatResponse answer(ChatRequest request, String documentRef) {
        String excerpt = request.getMessages().stream()
                .filter(message -> message.getRole() == ChatMessage.MessageRole.TOOL_RESPONSE)
                .reduce((first, second) -> second)
                .map(message -> ProtocolJson.readObject(message.getContent()))
                .map(reply -> ProtocolJson.readObject(ProtocolJson.write(object(reply.get("data")))))
                .map(data -> String.valueOf(data.get("excerpt")))
                .orElseThrow(() -> new IllegalStateException("EXAMPLE_TOOL_REPLY_MISSING"));
        String proposal = ProtocolJson.write(Map.of("answer", excerpt, "citations", List.of(documentRef)));
        return ChatResponse.builder()
                .content(proposal)
                .model(DocQaTask.MODEL)
                .finishReason("stop")
                .usage(new ChatResponse.Usage(PROMPT_TOKENS, COMPLETION_TOKENS, PROMPT_TOKENS + COMPLETION_TOKENS))
                .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }
}
