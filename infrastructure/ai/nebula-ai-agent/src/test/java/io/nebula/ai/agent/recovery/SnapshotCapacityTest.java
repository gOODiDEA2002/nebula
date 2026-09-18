package io.nebula.ai.agent.recovery;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.internal.SnapshotCapacity;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.ToolResultLimits;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import static io.nebula.ai.agent.recovery.RecoveryTestSupport.*;
import static org.assertj.core.api.Assertions.*;

class SnapshotCapacityTest {
    @Test void receiptWrapperIsIncludedAtTheExactPayloadBoundary() {
        int overhead = "{\"kind\":\"TOOL_RESULT\",\"value\":{}}".getBytes(StandardCharsets.UTF_8).length - 2;
        try (var ctx = context("run", "user")) {
            var exact = new ToolResultLimits(ProtocolJson.MAX_PAYLOAD_BYTES - overhead, 16384);
            SnapshotCapacity.requireReceipts(active(), List.of(exact), ctx);
            var tooLarge = new ToolResultLimits(exact.resultBytes() + 1, 16384);
            assertThatThrownBy(() -> SnapshotCapacity.requireReceipts(active(), List.of(tooLarge), ctx)).hasMessage("SNAPSHOT_LIMIT");
        }
    }

    @Test void fullSnapshotAndWholeBatchAreBoundedWithoutChangingFactsOrBudget() {
        var original = active();
        var large = Map.<String, Object>of("text", "x".repeat(900_000));
        var artifacts = IntStream.range(0, 3).mapToObj(i -> new Artifact("large-" + i, "SERVICE_CHECK", "v1", large,
                List.of(), "PARTIAL", PAST)).toList();
        var value = new AgentRunSnapshot(original.schemaVersion(), original.runId(), original.revision(), original.status(), original.request(),
                original.policy(), original.catalog(), original.budget(), original.phase(), large, artifacts, original.entities(),
                original.leaseUntil(), original.runDeadline(), original.eventSequence(), original.reasonCode());
        String before = ProtocolCodec.write(value);
        var limits = new ToolResultLimits(262144, 16384);
        try (var ctx = context("run", "user")) {
            SnapshotCapacity.requireReceipts(value, List.of(limits, limits), ctx);
            assertThatThrownBy(() -> SnapshotCapacity.requireReceipts(value, List.of(limits, limits, limits), ctx)).hasMessage("SNAPSHOT_LIMIT");
            assertThat(ProtocolCodec.write(value)).isEqualTo(before);
            assertThat(value.budget()).isEqualTo(original.budget());
        }
    }

    @Test void exceptionsWithoutMessagesAreNotMisclassifiedAsCapacityFailures() {
        assertThat(SnapshotCapacity.isCapacityFailure(new IllegalStateException())).isFalse();
        assertThat(SnapshotCapacity.isCapacityFailure(new IllegalArgumentException("SOURCE_SECRET"))).isFalse();
        assertThat(SnapshotCapacity.isCapacityFailure(SnapshotCapacity.exceeded())).isTrue();
    }

    @Test void metadataReserveIncludesWorstCaseJsonEscapingInsteadOfOnlyUtf8Characters() {
        var original = active();
        var artifacts = IntStream.range(0, 3).mapToObj(i -> new Artifact("large-" + i, "SERVICE_CHECK", "v1",
                Map.of("text", "x".repeat(1_048_000)), List.of(), "PARTIAL", PAST)).toList();
        var baseline = withStateSize(original, artifacts, 1_000_000);
        int size = ProtocolCodec.write(baseline).getBytes(StandardCharsets.UTF_8).length;
        int stateSize = 1_000_000 + ProtocolJson.MAX_ENVELOPE_BYTES - 2000 - size;
        var nearLimit = withStateSize(original, artifacts, stateSize);
        assertThat(ProtocolCodec.write(nearLimit).getBytes(StandardCharsets.UTF_8)).hasSize(ProtocolJson.MAX_ENVELOPE_BYTES - 2000);
        try (var ctx = context("run", "user")) {
            assertThatThrownBy(() -> SnapshotCapacity.requireClosable(nearLimit, ctx)).hasMessage("SNAPSHOT_LIMIT");
        }
    }

    @Test void controlledWriteReservesToolAndEffectReceiptsAtArtifactBoundary() {
        var original = active();
        var limits = new ToolResultLimits(1024, 1024);
        try (var ctx = context("run", "user")) {
            var at128 = withArtifacts(original, 125);
            SnapshotCapacity.requireReceipts(at128, List.of(limits), 1, ctx);
            var over128 = withArtifacts(original, 126);
            assertThatThrownBy(() -> SnapshotCapacity.requireReceipts(over128, List.of(limits), 1, ctx))
                    .hasMessage("SNAPSHOT_LIMIT");
        }
    }

    private static AgentRunSnapshot withStateSize(AgentRunSnapshot original, List<Artifact> artifacts, int characters) {
        return new AgentRunSnapshot(original.schemaVersion(), original.runId(), original.revision(), original.status(), original.request(),
                original.policy(), original.catalog(), original.budget(), original.phase(), Map.of("text", "x".repeat(characters)),
                artifacts, original.entities(), original.leaseUntil(), original.runDeadline(), original.eventSequence(), original.reasonCode());
    }

    private static AgentRunSnapshot withArtifacts(AgentRunSnapshot original, int count) {
        var artifacts = IntStream.range(0, count).mapToObj(index -> new Artifact("capacity-" + index,
                "SERVICE_CHECK", "v1", Map.of("index", index), List.of(), "COMPLETE", PAST)).toList();
        return new AgentRunSnapshot(original.schemaVersion(), original.runId(), original.revision(), original.status(), original.request(),
                original.policy(), original.catalog(), original.budget(), original.phase(), original.state(), artifacts,
                original.entities(), original.leaseUntil(), original.runDeadline(), original.eventSequence(), original.reasonCode());
    }
}
