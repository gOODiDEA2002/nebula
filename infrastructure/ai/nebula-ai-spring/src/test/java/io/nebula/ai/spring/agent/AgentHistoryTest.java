package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class AgentHistoryTest {
    static final ToolResultLimits LIMITS = new ToolResultLimits(262144, 16384);

    @Test void tenMixedRoundsPreserveRecentRoundsAndFoldOlderBodiesWithoutMutatingHistory() {
        var history = new AgentHistory();
        var originals = new ArrayList<Message>();
        for (int round = 0; round < 10; round++) {
            if (round % 3 == 1) {
                var assistant = AssistantMessage.builder().content("rejected proposal " + round).build();
                var repair = new UserMessage("Reason codes: MISSING_FACT");
                history.repair(assistant, repair, List.of("MISSING_FACT"));
                originals.addAll(List.of(assistant, repair));
            } else {
                var assistant = assistant(round);
                var results = List.of(result("call-" + round + "-a", "lookup", false),
                        result("call-" + round + "-b", "unresolved", true));
                var response = response(assistant, results);
                history.tools(assistant, response, results);
                originals.addAll(List.of(assistant, response));
            }
        }
        assertThat(history.project(0)).containsExactlyElementsOf(originals);
        assertThat(history.project(20)).containsExactlyElementsOf(originals);
        var folded = history.project(2);
        assertThat(folded).hasSize(20);
        assertThat(folded.subList(16, 20)).containsExactlyElementsOf(originals.subList(16, 20));
        for (int round = 0; round < 8; round++) {
            var old = (AssistantMessage) originals.get(round * 2);
            var projected = (AssistantMessage) folded.get(round * 2);
            assertThat(projected.getText()).isEmpty();
            assertThat(projected.getToolCalls()).containsExactlyElementsOf(old.getToolCalls());
            if (folded.get(round * 2 + 1) instanceof ToolResponseMessage tools) {
                var original = ((ToolResponseMessage) originals.get(round * 2 + 1)).getResponses();
                for (int index = 0; index < 2; index++) {
                    var reply = tools.getResponses().get(index);
                    assertThat(reply.id()).isEqualTo(original.get(index).id());
                    assertThat(reply.name()).isEqualTo(original.get(index).name());
                    var stub = ProtocolJson.readObject(reply.responseData());
                    assertThat(stub).containsEntry("omitted", true).containsEntry("toolId", index == 0 ? "lookup" : "unresolved");
                    assertThat(stub.get("coverage")).isEqualTo(ProtocolJson.readObject(original.get(index).responseData()).get("coverage"));
                    assertThat(stub).doesNotContainKey("data");
                    if (index == 1) assertThat(stub.get("error")).isEqualTo(Map.of("code", "UNKNOWN_WIRE_NAME", "retryable", false));
                }
            } else assertThat(folded.get(round * 2 + 1).getText()).contains("MISSING_FACT");
        }
        assertThat(GatewayChatModel.fromSdk(history.project(2))).usingRecursiveComparison()
                .ignoringFieldsMatchingRegexes(".*timestamp").isEqualTo(GatewayChatModel.fromSdk(folded));
        assertThat(history.project(0)).containsExactlyElementsOf(originals);
    }

    @Test void incompleteOrMismatchedToolRoundsCannotEnterHistory() {
        var history = new AgentHistory();
        var assistant = assistant(0);
        var results = List.of(result("call-0-a", "lookup", false));
        var partial = ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-0-a", "lookup_wire", "{}"))).build();
        assertThatThrownBy(() -> history.tools(assistant, partial, results)).isInstanceOf(IllegalArgumentException.class);
        var wrong = List.of(result("wrong", "lookup", false), result("call-0-b", "unresolved", true));
        assertThatThrownBy(() -> history.tools(assistant, response(assistant, wrong), wrong)).isInstanceOf(IllegalArgumentException.class);
        assertThat(history.project(0)).isEmpty();
    }

    @Test void finalizationToolCallRepairDropsIllegalCallAndArguments() {
        var history = new AgentHistory();
        history.repairFinalizationToolCall(new UserMessage("correct proposal"), List.of("FINALIZE_TOOL_CALL"));

        var projected = history.project(0);
        assertThat(projected).hasSize(2);
        assertThat(((AssistantMessage) projected.getFirst()).getToolCalls()).isEmpty();
        assertThat(projected.getFirst().getText()).isNotBlank();
        assertThat(projected.getLast().getText()).contains("correct proposal");
        assertThat(GatewayChatModel.fromSdk(projected).toString()).doesNotContain("arguments", "credential");
    }

    @Test void legalLargeCoverageKeepsTheProtocolEnvelopeLimitWhenFolded() {
        var history = new AgentHistory();
        var subjects = new ArrayList<SubjectCoverage>();
        for (int index = 0; index < 2000; index++) subjects.add(new SubjectCoverage(index + "汉".repeat(120),
                "DENIED", false, 0, "因".repeat(128), null));
        var denied = result("call", "unresolved", true);
        var large = new AgentToolResult(denied.schemaVersion(), denied.runId(), denied.invocationId(), denied.toolId(), denied.status(),
                denied.modelView(), denied.artifacts(), new ToolCoverage(2000, 0, 0, false, "DENIED", subjects),
                denied.usage(), denied.sourceTrace(), denied.error());
        var assistant = AssistantMessage.builder().content("original").toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", "invented", "{}"))).build();
        var response = ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call", "invented",
                ProtocolCodec.modelReply(large, new ToolResultLimits(4_194_304, 4_194_304))))).build();
        history.tools(assistant, response, List.of(large));
        history.repair(AssistantMessage.builder().content("reject").build(), new UserMessage("correct"), List.of("MISSING_FACT"));
        assertThat(history.project(0).get(1)).isEqualTo(response);
        var reference = ((ToolResponseMessage) history.project(1).get(1)).getResponses().getFirst().responseData();
        var coverage = tools.jackson.databind.json.JsonMapper.shared().readTree(reference).get("coverage");
        assertThat(coverage.get("requested").asInt()).isEqualTo(2000);
        assertThat(coverage.get("subjects").size()).isEqualTo(2000);
    }

    static AssistantMessage assistant(int round) {
        return AssistantMessage.builder().content("original reasoning 中文 \"quoted\" " + round).toolCalls(List.of(
                new AssistantMessage.ToolCall("call-" + round + "-a", "function", "lookup_wire", "{\"query\":\"中文\\\"\"}"),
                new AssistantMessage.ToolCall("call-" + round + "-b", "function", "invented", "{}"))).build();
    }

    static ToolResponseMessage response(AssistantMessage assistant, List<AgentToolResult> results) {
        var replies = new ArrayList<ToolResponseMessage.ToolResponse>();
        for (int index = 0; index < results.size(); index++) {
            var call = assistant.getToolCalls().get(index);
            replies.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), ProtocolCodec.modelReply(results.get(index), LIMITS)));
        }
        return ToolResponseMessage.builder().responses(replies).build();
    }

    static AgentToolResult result(String invocation, String toolId, boolean denied) {
        return new AgentToolResult("1.0", "run", invocation, toolId, denied ? "DENIED" : "OK",
                denied ? Map.of() : Map.of("body", "accepted fact 中文 \"quote\""), List.of(),
                new ToolCoverage(1, denied ? 0 : 1, denied ? 0 : 1, !denied, denied ? "UNKNOWN_WIRE_NAME" : "NONE",
                        List.of(new SubjectCoverage("subject", denied ? "DENIED" : "FOUND", !denied, denied ? 0 : 1, denied ? "TOOL_DENIED" : "NONE", null))),
                new ToolUsage(denied ? 0 : 1, 0, 0, 0),
                List.of(new SourceTrace("trace", toolId, "binding", denied ? "NOT_CHECKED" : "PASSED", !denied, denied ? "DENIED" : "OK",
                        denied ? 0 : 1, 0, "UNKNOWN", null, null, denied ? "UNKNOWN_WIRE_NAME" : null)),
                denied ? new ToolError("UNKNOWN_WIRE_NAME", false) : null);
    }
}
