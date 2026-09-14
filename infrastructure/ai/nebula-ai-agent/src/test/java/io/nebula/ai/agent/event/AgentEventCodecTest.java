package io.nebula.ai.agent.event;

import io.nebula.ai.agent.schema.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class AgentEventCodecTest {
    @ParameterizedTest
    @ValueSource(strings = {"PHASE_UNDERSTAND", "PHASE_DISCOVER", "PHASE_VERIFY", "PHASE_FINALIZE",
            "MODEL_TURN", "TOOL_BATCH_STARTED", "TOOL_BATCH_RETURNED", "TOOL_BATCH_ACCEPTED"})
    void progressCodesRoundTripWithoutChangingTheEventSchema(String code) {
        var event = new AgentEvent("1.0", "run", 0, 1, AgentEvent.Kind.HINT, null, code, null);
        assertThat(ProtocolCodec.readEvent(ProtocolCodec.write(event))).isEqualTo(event);
        assertThat(ProtocolCodec.write(event)).doesNotContain("status", "snapshotRef", "null");
    }

    @Test void hintAndCommittedEventUseTheBundledSchemaAndExactPositions() {
        var hint = new AgentEvent("1.0", "run", 0, 1, AgentEvent.Kind.HINT, null, "START", null);
        var committed = RunEventChannel.committedEvent("run", EventPosition.MAX_REVISION, "COMPLETED");
        assertThat(ProtocolCodec.readEvent(ProtocolCodec.write(hint))).isEqualTo(hint);
        assertThat(ProtocolCodec.readEvent(ProtocolCodec.write(committed))).isEqualTo(committed);
        assertThat(ProtocolCodec.write(hint)).doesNotContain("status", "snapshotRef", "null");
        assertThat(ProtocolCodec.write(committed)).doesNotContain("code", "null");
    }

    @ParameterizedTest @ValueSource(strings = {"foreign", "duplicate", "wrongPosition", "badReference", "version", "hintStatus"})
    void invalidWireEventsCannotReachTheConsumer(String kind) {
        String valid = ProtocolCodec.write(RunEventChannel.committedEvent("run", 1, "COMPLETED"));
        String raw = switch (kind) {
            case "foreign" -> valid.replace("\"schemaVersion\"", "\"credential\":\"private\",\"schemaVersion\"");
            case "duplicate" -> valid.replace("\"runId\":\"run\"", "\"runId\":\"other\",\"runId\":\"run\"");
            case "wrongPosition" -> valid.replace("1048576", "1048577");
            case "badReference" -> valid.replace("run:1", "run:2");
            case "version" -> valid.replace("1.0", "2.0");
            case "hintStatus" -> valid.replace("SNAPSHOT_COMMITTED", "HINT");
            default -> throw new AssertionError();
        };
        assertThatThrownBy(() -> ProtocolCodec.readEvent(raw)).isInstanceOf(RuntimeException.class);
    }
}
