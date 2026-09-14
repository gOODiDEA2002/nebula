package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.tool.AgentToolResult;
import org.springframework.ai.chat.messages.*;
import java.util.ArrayList;
import java.util.List;

/** 单次运行的完整轮次；折叠只生成请求投影，不修改原文或业务收据。 */
final class AgentHistory {
    private final List<Round> rounds = new ArrayList<>();

    void tools(AssistantMessage assistant, ToolResponseMessage response, List<AgentToolResult> results) {
        var calls = assistant.getToolCalls();
        var replies = response.getResponses();
        if (calls.isEmpty() || calls.size() != replies.size() || calls.size() != results.size()
                || calls.stream().map(AssistantMessage.ToolCall::id).distinct().count() != calls.size()) {
            throw new IllegalArgumentException("INCOMPLETE_HISTORY_ROUND");
        }
        var references = new ArrayList<ToolResponseMessage.ToolResponse>();
        for (int index = 0; index < calls.size(); index++) {
            var call = calls.get(index); var reply = replies.get(index); var result = results.get(index);
            if (!call.id().equals(reply.id()) || !call.name().equals(reply.name()) || !call.id().equals(result.invocationId())) {
                throw new IllegalArgumentException("INCOMPLETE_HISTORY_ROUND");
            }
            references.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), ProtocolCodec.modelReference(result)));
        }
        rounds.add(new Round(List.of(assistant, response), List.of(withoutBody(assistant),
                ToolResponseMessage.builder().responses(references).build())));
    }

    void repair(AssistantMessage assistant, UserMessage repair, List<String> reasons) {
        if (!assistant.getToolCalls().isEmpty() || reasons.isEmpty()) throw new IllegalArgumentException("INCOMPLETE_HISTORY_ROUND");
        rounds.add(new Round(List.of(assistant, repair), List.of(withoutBody(assistant),
                new UserMessage("Proposal rejected. Reason codes: " + String.join(",", reasons)))));
    }

    void repairFinalizationToolCall(UserMessage repair, List<String> reasons) {
        if (reasons.isEmpty()) throw new IllegalArgumentException("INCOMPLETE_HISTORY_ROUND");
        // FINALIZE 阶段不保留或回放非法工具参数，也不伪造工具响应。
        var sanitized = AssistantMessage.builder().content("The finalization response was rejected.").build();
        rounds.add(new Round(List.of(sanitized, repair), List.of(sanitized,
                new UserMessage("Proposal rejected. Reason codes: " + String.join(",", reasons)))));
    }

    List<Message> project(int retainedRounds) {
        if (retainedRounds < 0) throw new IllegalArgumentException("INVALID_HISTORY_WINDOW");
        int retainedFrom = retainedRounds == 0 ? 0 : Math.max(0, rounds.size() - retainedRounds);
        var messages = new ArrayList<Message>();
        for (int index = 0; index < rounds.size(); index++) {
            var round = rounds.get(index);
            messages.addAll(index < retainedFrom ? round.reference() : round.original());
        }
        return List.copyOf(messages);
    }

    private static AssistantMessage withoutBody(AssistantMessage original) {
        return AssistantMessage.builder().content("").toolCalls(original.getToolCalls()).build();
    }

    private record Round(List<Message> original, List<Message> reference) { }
}
