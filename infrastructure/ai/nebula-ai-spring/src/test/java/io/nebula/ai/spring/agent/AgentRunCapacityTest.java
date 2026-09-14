package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.api.AgentTaskPolicy;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.core.model.ChatResponse;
import io.nebula.ai.core.model.ToolCall;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import static io.nebula.ai.spring.agent.SpringAiAgentRuntimeTest.*;
import static org.assertj.core.api.Assertions.*;

class AgentRunCapacityTest {
    private static List<Artifact> artifacts(Fixture f, int count, String prefix) {
        return IntStream.range(0, count).mapToObj(i -> new Artifact(prefix + i, "RESULT", "1.0", Map.of("value", i),
                List.of(), "COMPLETE", f.context.now().toString())).toList();
    }

    @Test void initialStateMustLeaveRoomForAStoredFailureBeforeBeginOrModel() {
        try (var f = new Fixture()) {
            f.initialArtifacts = artifacts(f, 128, "seed-");
            assertThatThrownBy(f::execute).hasMessage("SNAPSHOT_LIMIT");
            assertThat(f.store.begins).isZero(); assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero();
        }
    }

    @Test void batchWithoutReceiptCapacityNeverDispatchesAndStillCountsTheProposal() {
        try (var f = new Fixture()) {
            f.initialArtifacts = artifacts(f, 127, "seed-");
            f.responses.add(tool("call", "lookup_wire", "{}"));
            var result = f.execute().snapshot();
            assertThat(result.status()).isEqualTo("FAILED"); assertThat(result.reasonCode()).isEqualTo("SNAPSHOT_LIMIT");
            assertThat(result.artifacts()).hasSize(128).containsAll(f.initialArtifacts);
            assertThat(f.toolCalls).isZero(); assertThat(f.modelCalls).isEqualTo(1);
            assertThat(result.budget().counters().tools()).isEqualTo(1); assertThat(result.budget().counters().remote()).isZero();
            assertThat(f.events).noneMatch(e -> e.type() == AgentEvent.Kind.HINT && e.code().startsWith("TOOL_BATCH_"));
        }
    }

    @Test void completeBatchByteBoundIsCheckedBeforeAnySourceCall() {
        try (var f = new Fixture()) {
            f.responses.add(ChatResponse.builder().content("").toolCalls(IntStream.range(0, 16)
                    .mapToObj(i -> new ToolCall("call-" + i, "lookup_wire", "{}")).toList()).finishReason("tool_calls")
                    .usage(new ChatResponse.Usage(10, 5, 15)).build());
            var result = f.execute().snapshot();
            assertThat(result.reasonCode()).isEqualTo("SNAPSHOT_LIMIT");
            assertThat(result.budget().counters().tools()).isEqualTo(16);
            assertThat(f.toolCalls).isZero(); assertThat(f.modelCalls).isEqualTo(1);
        }
    }

    @Test void oversizedStateUpdateKeepsPriorStateAndTheAlreadyExecutedToolReceipt() {
        try (var f = new Fixture()) {
            f.initialArtifacts = artifacts(f, 126, "seed-");
            f.policy = new DelegatingPolicy(f.policy) {
                @Override public TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result) {
                    return new TaskUpdate("1.0", run.runId(), Map.of("verified", true), List.of(f.artifact("RESULT")), List.of());
                }
            };
            f.responses.add(tool("call", "lookup_wire", "{}"));
            var result = f.execute().snapshot();
            assertThat(result.reasonCode()).isEqualTo("SNAPSHOT_LIMIT");
            assertThat(result.state()).containsEntry("verified", false);
            assertThat(result.artifacts()).hasSize(128).containsAll(f.initialArtifacts).noneMatch(a -> a.artifactId().equals("result"));
            assertThat(result.artifacts()).filteredOn(RuntimeArtifacts::reserved).extracting(a -> a.payload().get("kind"))
                    .containsExactly("TOOL_RESULT", "TERMINAL");
            assertThat(result.budget().counters().remote()).isEqualTo(1); assertThat(f.toolCalls).isEqualTo(1);
            assertThat(f.modelCalls).isEqualTo(1);
        }
    }

    @Test void terminalCommitMayConsumeTheReservedSlotAndFillTheExactArtifactLimit() {
        try (var f = new Fixture()) {
            f.initialVerified = true; f.initialArtifacts = artifacts(f, 126, "seed-");
            f.responses.add(draft("accept"));
            var result = f.execute().snapshot();
            assertThat(result.status()).isEqualTo("COMPLETED");
            assertThat(result.artifacts()).hasSize(128).containsAll(f.initialArtifacts);
            assertThat(ProtocolCodec.readSnapshot(ProtocolCodec.write(result))).isEqualTo(result);
        }
    }

    @Test void oversizedFinalProposalCannotPublishSuccessOrDiscardAcceptedArtifacts() {
        try (var f = new Fixture()) {
            f.initialVerified = true; f.initialArtifacts = artifacts(f, 127, "seed-");
            f.responses.add(draft("accept"));
            var result = f.execute().snapshot();
            assertThat(result.status()).isEqualTo("FAILED"); assertThat(result.reasonCode()).isEqualTo("SNAPSHOT_LIMIT");
            assertThat(result.artifacts()).hasSize(128).containsAll(f.initialArtifacts).noneMatch(a -> a.artifactId().equals("result"));
            assertThat(f.events).filteredOn(e -> e.type() == AgentEvent.Kind.SNAPSHOT_COMMITTED)
                    .extracting(AgentEvent::status).containsExactly("FAILED");
            assertThat(f.finalizeCalls).isEqualTo(1); assertThat(f.modelCalls).isEqualTo(1);
        }
    }

    @Test void rejectedProposalDoesNotMutateTheArtifactIndexBeforeCapacityValidation() {
        try (var f = new Fixture()) {
            f.initialVerified = true; f.initialArtifacts = artifacts(f, 127, "seed-");
            f.responses.add(draft("reject"));
            var result = f.execute().snapshot();
            assertThat(result.reasonCode()).isEqualTo("SNAPSHOT_LIMIT");
            assertThat(result.artifacts()).hasSize(128).containsAll(f.initialArtifacts);
            assertThat(result.artifacts()).filteredOn(RuntimeArtifacts::reserved).extracting(a -> a.payload().get("kind")).containsExactly("TERMINAL");
            assertThat(f.store.commits).extracting(AgentRunSnapshot::status).containsExactly("FAILED");
        }
    }

    @Test void cancellationAndOversizedFinishStillPersistCancellationWithoutCallingPolicyTwice() {
        try (var f = new Fixture()) {
            f.initialArtifacts = artifacts(f, 127, "seed-");
            int[] finishes = {0};
            f.policy = new DelegatingPolicy(f.policy) {
                @Override public TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason) {
                    finishes[0]++;
                    return new TerminalDecision("1.0", "PARTIAL", "HAS_RESULT", artifacts(f, 2, "finish-"), List.of());
                }
            };
            f.context.cancellation().cancel();
            var result = f.execute().snapshot();
            assertThat(result.status()).isEqualTo("CANCELLED"); assertThat(result.reasonCode()).isEqualTo("SNAPSHOT_LIMIT");
            assertThat(result.artifacts()).hasSize(128).containsAll(f.initialArtifacts);
            assertThat(finishes[0]).isEqualTo(1); assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero();
        }
    }

    private static class DelegatingPolicy implements AgentTaskPolicy {
        private final AgentTaskPolicy delegate;
        DelegatingPolicy(AgentTaskPolicy delegate) { this.delegate = delegate; }
        public TaskAssessment assess(AgentRunView run) { return delegate.assess(run); }
        public TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result) { return delegate.acceptToolResult(run, result); }
        public FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal) { return delegate.finalizeResult(run, proposal); }
        public TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason) { return delegate.finishWithAvailableResult(run, reason); }
    }
}
