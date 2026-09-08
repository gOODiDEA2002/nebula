package io.nebula.examples.agent;

import io.nebula.ai.agent.api.AgentRuntime;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.model.AgentRunResult;
import io.nebula.examples.agent.tool.DocumentLibrary;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 完整跑通一次运行：一次工具调用 + 一次终态提交，并证明 modelView 与 artifacts 是分开的。 */
class AgentExampleRunTest {

    private final ExampleFixture fixture = new ExampleFixture();

    @Test
    @DisplayName("完整运行：取证一次、终态提交一次，答案只引用被投影后的摘录")
    void completeRunCommitsTerminalSnapshotWithOneToolCall() {
        String runId = "run-complete-1";
        var request = ExampleFixture.request(runId, "handbook", "handbook/leave-policy");

        fixture.runner().run(application -> {
            var runtime = application.getBean(AgentRuntime.class);
            AgentRunResult result;
            try (var context = fixture.context(runId)) {
                result = runtime.execute(request, context);
            }
            var snapshot = result.snapshot();

            assertThat(result.reused()).isFalse();
            assertThat(snapshot.status()).isEqualTo("COMPLETED");
            assertThat(snapshot.reasonCode()).isNull();

            // 工具确实被派发了一次，预算里也确实记了一次远端请求。
            assertThat(fixture.source.dispatches()).isEqualTo(1);
            assertThat(snapshot.budget().counters().remote()).isEqualTo(1);
            // 两轮模型：第一轮要工具，第二轮出终稿。
            assertThat(fixture.gateway.turns()).isEqualTo(2);
            assertThat(snapshot.budget().counters().models()).isEqualTo(2);
            assertThat(snapshot.budget().counters().tools()).isEqualTo(1);

            // 终态制品：业务答案落在 ANSWER 上，正文只出现在证据制品里。
            var answer = businessArtifact(snapshot.artifacts(), "ANSWER");
            var document = DocumentLibrary.sample().find("handbook/leave-policy").orElseThrow();
            assertThat(answer.payload()).containsEntry("answer", document.excerpt());
            assertThat(answer.payload()).containsEntry("documentRef", "handbook/leave-policy");

            var evidence = businessArtifact(snapshot.artifacts(), "EVIDENCE");
            assertThat(evidence.payload()).containsEntry("fullText", document.fullText());

            // 关键分离：模型可见的 modelView 里没有正文，正文只在应用侧制品里。
            var toolRecord = toolResultRecord(snapshot.artifacts());
            assertThat(modelView(toolRecord)).containsOnlyKeys("documentRef", "title", "excerpt");
            assertThat(modelView(toolRecord)).doesNotContainKey("fullText");

            // 状态提交：CREATED(0) 之后每一次都有对应的已提交事件，最后一条是 COMPLETED。
            var committed = fixture.events.events().stream()
                    .filter(event -> event.type() == AgentEvent.Kind.SNAPSHOT_COMMITTED).toList();
            assertThat(committed).isNotEmpty();
            assertThat(committed.getLast().status()).isEqualTo("COMPLETED");
            assertThat(committed.getLast().revision()).isEqualTo(snapshot.revision());

            // 事件里也有过程提示，但提示不携带业务结论。
            assertThat(fixture.events.events()).anyMatch(event -> event.type() == AgentEvent.Kind.HINT
                    && "MODEL_TURN".equals(event.code()));

            // 模型尝试账本：两次尝试都已结清，没有留下崩溃窗口内的悬空记录。
            assertThat(fixture.ledger.entries()).hasSize(2);
            assertThat(fixture.ledger.unsettled()).isEmpty();
        });
    }

    @Test
    @DisplayName("同一 runId 重复执行返回既有终态，不重复调用工具")
    void repeatedExecutionReusesCommittedTerminalSnapshot() {
        String runId = "run-complete-2";
        var request = ExampleFixture.request(runId, "handbook", "handbook/expense");

        fixture.runner().run(application -> {
            var runtime = application.getBean(AgentRuntime.class);
            try (var first = fixture.context(runId)) {
                assertThat(runtime.execute(request, first).snapshot().status()).isEqualTo("COMPLETED");
            }
            int dispatchesAfterFirst = fixture.source.dispatches();
            try (var second = fixture.context(runId)) {
                var repeat = runtime.execute(request, second);
                assertThat(repeat.reused()).isTrue();
                assertThat(repeat.snapshot().status()).isEqualTo("COMPLETED");
            }
            assertThat(fixture.source.dispatches()).isEqualTo(dispatchesAfterFirst);
        });
    }

    private static Artifact businessArtifact(List<Artifact> artifacts, String type) {
        return artifacts.stream().filter(artifact -> artifact.type().equals(type)).findFirst().orElseThrow();
    }

    private static Artifact toolResultRecord(List<Artifact> artifacts) {
        return artifacts.stream()
                .filter(artifact -> artifact.type().equals("AGENT_EXECUTION_RECORD")
                        && "TOOL_RESULT".equals(artifact.payload().get("kind")))
                .findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> modelView(Artifact toolRecord) {
        var value = (Map<String, Object>) toolRecord.payload().get("value");
        return (Map<String, Object>) value.get("modelView");
    }
}
