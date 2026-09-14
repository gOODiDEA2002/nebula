package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentProgressEventsTest {
    @Test void realPhaseAndToolBoundariesArePublishedInExecutionOrder() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            SpringAiAgentRuntimeTest.happy(f);

            AgentRunSnapshot result = f.execute().snapshot();

            assertThat(result.status()).isEqualTo("COMPLETED");
            assertThat(f.events).filteredOn(event -> event.type() == AgentEvent.Kind.HINT)
                    .extracting(AgentEvent::code)
                    .containsExactly("PHASE_VERIFY", "MODEL_TURN", "TOOL_BATCH_STARTED", "TOOL_BATCH_RETURNED",
                            "TOOL_BATCH_ACCEPTED", "PHASE_FINALIZE", "MODEL_TURN");
        }
    }

    @Test void rejectedFinalizeToolCallDoesNotPublishToolBatchProgressOrInvokeSource() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            f.initialVerified = true;
            f.responses.add(SpringAiAgentRuntimeTest.tool("illegal", "lookup_wire", "{}"));
            f.responses.add(SpringAiAgentRuntimeTest.draft("accept"));

            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.toolCalls).isZero();
            assertThat(f.events).filteredOn(event -> event.type() == AgentEvent.Kind.HINT)
                    .extracting(AgentEvent::code)
                    .containsExactly("PHASE_FINALIZE", "MODEL_TURN", "MODEL_TURN");
        }
    }

    @Test void deliveryFailureDoesNotChangeCommittedTerminalResult() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            f.failSink = true;
            SpringAiAgentRuntimeTest.happy(f);

            assertThat(f.execute().snapshot().status()).isEqualTo("COMPLETED");
            assertThat(f.toolCalls).isEqualTo(1);
            assertThat(f.store.commits).extracting(AgentRunSnapshot::status)
                    .containsExactly("RUNNING", "COMPLETED");
        }
    }

    @Test void exhaustedFinalizationModelBudgetKeepsReasonAndNeverExecutesTool() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture(1)) {
            f.initialVerified = true;
            f.responses.add(SpringAiAgentRuntimeTest.tool("illegal", "lookup_wire", "{}"));

            AgentRunSnapshot result = f.execute().snapshot();
            assertThat(result.reasonCode()).isEqualTo("MODEL_LIMIT");
            assertThat(result.reasonCode()).isNotEqualTo("POLICY_VIOLATION");
            assertThat(f.modelCalls).isEqualTo(1);
            assertThat(f.toolCalls).isZero();
        }
    }

    @Test void rejectedPolicyUpdateDoesNotPublishAcceptedProgress() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            f.badUpdate = true;
            SpringAiAgentRuntimeTest.happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("FAILED");
            assertThat(f.events).filteredOn(event -> event.type() == AgentEvent.Kind.HINT)
                    .extracting(AgentEvent::code)
                    .contains("TOOL_BATCH_STARTED", "TOOL_BATCH_RETURNED")
                    .doesNotContain("TOOL_BATCH_ACCEPTED");
        }
    }

    @Test void cancelledBeforeDispatchDoesNotInventToolProgress() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            f.context.cancellation().cancel();
            assertThat(f.execute().snapshot().status()).isEqualTo("CANCELLED");
            assertThat(f.events).noneMatch(event -> event.type() == AgentEvent.Kind.HINT
                    && event.code().startsWith("TOOL_BATCH_"));
        }
    }

    @Test void cancellationDuringLastAcceptanceDoesNotPublishAcceptedProgress() {
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            var original = f.policy;
            f.policy = new io.nebula.ai.agent.api.AgentTaskPolicy() {
                public io.nebula.ai.agent.model.TaskAssessment assess(io.nebula.ai.agent.model.AgentRunView run) {
                    return original.assess(run);
                }
                public io.nebula.ai.agent.model.TaskUpdate acceptToolResult(io.nebula.ai.agent.model.AgentRunView run,
                        io.nebula.ai.agent.tool.AgentToolResult result) {
                    var update = original.acceptToolResult(run, result);
                    f.context.cancellation().cancel();
                    return update;
                }
                public io.nebula.ai.agent.model.FinalizationResult finalizeResult(io.nebula.ai.agent.model.AgentRunView run,
                        io.nebula.ai.agent.model.ValidatedProposal proposal) { return original.finalizeResult(run, proposal); }
                public io.nebula.ai.agent.model.TerminalDecision finishWithAvailableResult(io.nebula.ai.agent.model.AgentRunView run,
                        io.nebula.ai.agent.model.StopReason reason) { return original.finishWithAvailableResult(run, reason); }
            };
            SpringAiAgentRuntimeTest.happy(f);
            assertThat(f.execute().snapshot().status()).isEqualTo("CANCELLED");
            assertThat(f.events).filteredOn(event -> event.type() == AgentEvent.Kind.HINT)
                    .extracting(AgentEvent::code).doesNotContain("TOOL_BATCH_ACCEPTED");
        }
    }
}
