package io.nebula.examples.agent;

import io.nebula.ai.agent.api.AgentRuntime;
import io.nebula.ai.agent.artifact.Artifact;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 越权工具调用：在派发之前就被拒，远端调用数必须是 0。 */
class AgentExampleScopeRejectionTest {

    private final ExampleFixture fixture = new ExampleFixture();

    @Test
    @DisplayName("请求授权集合之外的文档：SCOPE_REJECTED、来源零派发、远端计数为 0")
    void outOfScopeToolCallIsRejectedBeforeDispatch() {
        String runId = "run-scope-1";
        // 任务授权集合是 handbook，但请求的是 finance 下的文档。
        var request = ExampleFixture.request(runId, "handbook", "finance/salary-table");

        fixture.runner().run(application -> {
            var snapshot = execute(application.getBean(AgentRuntime.class), runId, request);

            assertThat(snapshot.status()).isEqualTo("FAILED");
            assertThat(snapshot.reasonCode()).isEqualTo("TASK_FAILED");

            // 核心断言：来源根本没有被调用，远端计量为零。
            assertThat(fixture.source.dispatches()).isZero();
            assertThat(snapshot.budget().counters().remote()).isZero();

            // 工具收据仍然留档：状态是 SCOPE_REJECTED，且轨迹里明确记着「未派发、范围检查被拒」。
            var record = toolResultRecord(snapshot.artifacts());
            var value = value(record);
            assertThat(value.get("status")).isEqualTo("SCOPE_REJECTED");
            var trace = sourceTrace(value);
            assertThat(trace).hasSize(1);
            assertThat(trace.getFirst()).containsEntry("dispatched", false)
                    .containsEntry("scopeCheck", "REJECTED")
                    .containsEntry("errorCode", "SCOPE_REJECTED");
            assertThat(((Number) trace.getFirst().get("returnedCount")).intValue()).isZero();

            // 任务状态记录了这次拒绝，策略据此直接判失败，不允许无证据作答。
            assertThat(snapshot.state()).containsEntry("lastToolStatus", "SCOPE_REJECTED");
            assertThat(snapshot.artifacts()).noneMatch(artifact -> artifact.type().equals("ANSWER"));
        });
    }

    private io.nebula.ai.agent.model.AgentRunSnapshot execute(AgentRuntime runtime, String runId,
                                                             io.nebula.ai.agent.model.AgentRunRequest request) {
        try (var context = fixture.context(runId)) {
            return runtime.execute(request, context).snapshot();
        }
    }

    private static Artifact toolResultRecord(List<Artifact> artifacts) {
        return artifacts.stream()
                .filter(artifact -> artifact.type().equals("AGENT_EXECUTION_RECORD")
                        && "TOOL_RESULT".equals(artifact.payload().get("kind")))
                .findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> value(Artifact record) {
        return (Map<String, Object>) record.payload().get("value");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sourceTrace(Map<String, Object> value) {
        Object trace = value.get("sourceTrace");
        return trace == null ? List.of() : (List<Map<String, Object>>) trace;
    }
}
