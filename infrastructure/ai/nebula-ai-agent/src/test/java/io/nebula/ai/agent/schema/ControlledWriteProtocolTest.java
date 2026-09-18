package io.nebula.ai.agent.schema;

import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.TaskPolicyVersion;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ControlledWriteProtocolTest {
    private static final Map<String, Object> SCHEMA = Map.of("type", "object", "additionalProperties", false);

    @Test
    void v1RoundTripOmitsExecutionModeAndKeepsItsFingerprintStable() {
        var snapshot = snapshot("1.0", readDescriptor());
        String first = ProtocolCodec.write(snapshot);
        var decoded = ProtocolCodec.readSnapshot(first);
        String second = ProtocolCodec.write(decoded);

        assertThat(first).doesNotContain("executionMode").isEqualTo(second);
        assertThat(ProtocolCodec.fingerprint(snapshot)).isEqualTo(ProtocolCodec.fingerprint(decoded));
        assertThat(decoded.catalog().getFirst().executionMode().name()).isEqualTo("READ_ONLY");
    }

    @Test
    void v2RequiresAndRoundTripsTheExplicitControlledWriteMode() {
        var snapshot = snapshot("2.0", writeDescriptor());
        String raw = ProtocolCodec.write(snapshot);

        assertThat(raw).contains("\"executionMode\":\"CONTROLLED_WRITE\"");
        assertThat(ProtocolCodec.readSnapshot(raw)).isEqualTo(snapshot);
        assertThatThrownBy(() -> ProtocolCodec.readSnapshot(raw.replace("\"2.0\"", "\"3.0\"")))
                .hasMessageContaining("VERSION");
    }

    @Test
    void v1SnapshotAndRecoveryEnvelopesRejectV2EffectRecords() {
        String effectArtifact = "{\"artifactId\":\"effect\",\"type\":\"AGENT_EXECUTION_RECORD\","
                + "\"schemaVersion\":\"2.0\",\"payload\":{\"kind\":\"TOOL_EFFECT_REFERENCE\",\"value\":{}},"
                + "\"evidenceRefs\":[],\"completeness\":\"COMPLETE\",\"createdAt\":\"2026-09-18T00:00:00Z\"}";
        String snapshot = ProtocolCodec.write(snapshot("1.0", readDescriptor()))
                .replace("\"artifacts\":[]", "\"artifacts\":[" + effectArtifact + "]");

        assertThatThrownBy(() -> ProtocolCodec.readSnapshot(snapshot))
                .hasMessageContaining("SNAPSHOT_EXECUTION_RECORD_VERSION");
        var view = Map.of("schemaVersion", "1.0", "snapshot", ProtocolJson.readObject(snapshot),
                "observedAt", "2026-09-18T00:03:00Z");
        assertThatThrownBy(() -> ProtocolCodec.readRecoveryView(ProtocolJson.write(view)))
                .hasMessageContaining("SNAPSHOT_EXECUTION_RECORD_VERSION");

        var terminal = new LinkedHashMap<String, Object>(ProtocolJson.readObject(snapshot));
        terminal.put("status", "FAILED"); terminal.put("reasonCode", "RUN_EXPIRED");
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", "1.0"); result.put("outcome", "FINALIZED"); result.put("runId", "run");
        result.put("observedRevision", 0); result.put("committed", terminal);
        assertThatThrownBy(() -> ProtocolCodec.readRecoveryResult(ProtocolJson.write(result)))
                .hasMessageContaining("SNAPSHOT_EXECUTION_RECORD_VERSION");
    }

    private static AgentRunSnapshot snapshot(String version, ToolCatalogSnapshot.Descriptor descriptor) {
        var request = new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", Map.of(),
                AgentRunRequest.hash("task", "v1", Map.of(), null), null);
        var limits = new ExecutionBudget.Limits(2, 4, 4, 1000, 100);
        var deadlines = new ExecutionBudget.Deadlines(1000, 2000, 3000, 1);
        var counters = new ExecutionBudget.Snapshot(0, 0, 0, 0, 0, 0, 0, false, 0, null);
        return new AgentRunSnapshot(version, "run", 0, "RUNNING", request,
                new TaskPolicyVersion("task", "v1", "catalog", "state", "artifact", "projection"),
                List.of(descriptor), new AgentBudgetSnapshot(limits, deadlines, counters, 0, 1), "PHASE",
                Map.of(), List.of(), List.of(), "2026-09-18T00:01:00Z", "2026-09-18T00:02:00Z", 0, null);
    }

    private static ToolCatalogSnapshot.Descriptor readDescriptor() {
        return new ToolCatalogSnapshot.Descriptor("read", "read.local", "read_document", "catalog", true,
                Set.of(), ToolCatalogSnapshot.DataClass.PUBLIC, "projection", SCHEMA, SCHEMA, Map.of());
    }

    private static ToolCatalogSnapshot.Descriptor writeDescriptor() {
        return ToolCatalogSnapshot.Descriptor.controlledWrite("replace", "replace.local", "replace_text", "catalog",
                Set.of(), ToolCatalogSnapshot.DataClass.DELEGATED, "projection", SCHEMA, SCHEMA, Map.of());
    }
}
