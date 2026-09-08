package io.nebula.ai.agent.recovery;

import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.function.Function;
import static io.nebula.ai.agent.recovery.RecoveryTestSupport.*;
import static org.assertj.core.api.Assertions.*;

class RecoveryProtocolTest {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(tools.jackson.databind.cfg.JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    @Test void allRecoveryValuesRoundTripIncludingExactBusinessNullsAndNumbers() {
        var view = new RecoveryView("1.0", active(), NOW);
        var decision = new RecoveryDecision("PARTIAL", "RUN_EXPIRED");
        var saved = terminal(view.snapshot(), decision);
        var result = new RecoveryResult("1.0", RecoveryResult.Outcome.FINALIZED, "run", saved.revision(), saved);
        assertThat(ProtocolCodec.readRecoveryView(ProtocolCodec.write(view))).isEqualTo(view);
        assertThat(ProtocolCodec.readRecoveryDecision(ProtocolCodec.write(decision))).isEqualTo(decision);
        assertThat(ProtocolCodec.readRecoveryResult(ProtocolCodec.write(result))).isEqualTo(result);
        assertThat(ProtocolCodec.write(result)).contains("\"unknown\":null", "25.0000000000000001");
        assertThat(ProtocolCodec.write(view)).doesNotContain("\"stopReason\":null", "\"previousSnapshotRef\":null");
        for (var outcome : new RecoveryResult.Outcome[]{RecoveryResult.Outcome.NOOP, RecoveryResult.Outcome.CONFLICT}) {
            var unchanged = new RecoveryResult("1.0", outcome, "run", 7, null);
            assertThat(ProtocolCodec.write(unchanged)).doesNotContain("committed");
            assertThat(ProtocolCodec.readRecoveryResult(ProtocolCodec.write(unchanged))).isEqualTo(unchanged);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"recoveryView", "recoveryDecision", "recoveryResult"})
    void everyRequiredFieldAndUnknownEnvelopeFieldIsChecked(String kind) {
        var decision = new RecoveryDecision("FAILED", "RUN_EXPIRED");
        Object value = switch (kind) {
            case "recoveryView" -> new RecoveryView("1.0", active(), NOW);
            case "recoveryDecision" -> decision;
            default -> new RecoveryResult("1.0", RecoveryResult.Outcome.FINALIZED, "run", 8, terminal(active(), decision));
        };
        Function<String, ?> reader = switch (kind) {
            case "recoveryView" -> ProtocolCodec::readRecoveryView;
            case "recoveryDecision" -> ProtocolCodec::readRecoveryDecision;
            default -> ProtocolCodec::readRecoveryResult;
        };
        var original = (ObjectNode) JSON.readTree(ProtocolCodec.write(value));
        assertThat(reader.apply(original.toString())).isEqualTo(value);
        for (var required : JSON.valueToTree(ProtocolCodec.schemas().get(kind)).path("required")) {
            String key = required.asString(); var missing = original.deepCopy(); missing.remove(key);
            assertThatThrownBy(() -> reader.apply(missing.toString())).isInstanceOf(RuntimeException.class);
            var nil = original.deepCopy(); nil.putNull(key);
            assertThatThrownBy(() -> reader.apply(nil.toString())).isInstanceOf(RuntimeException.class);
        }
        var extra = original.deepCopy(); extra.put("foreignOwner", "other");
        assertThatThrownBy(() -> reader.apply(extra.toString())).isInstanceOf(RuntimeException.class);
        if (original.has("schemaVersion")) {
            var version = original.deepCopy(); version.put("schemaVersion", "2.0");
            assertThatThrownBy(() -> reader.apply(version.toString())).isInstanceOf(RuntimeException.class);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"extra", "budget-null", "bad-input-hash", "run", "missing-request"})
    void nestedSnapshotIsValidatedByItsOwnProtocolNotJustAsAnObject(String corruption) {
        var view = (ObjectNode) JSON.readTree(ProtocolCodec.write(new RecoveryView("1.0", active(), NOW)));
        var nested = (ObjectNode) view.get("snapshot");
        switch (corruption) {
            case "extra" -> nested.put("secret", "not-allowed");
            case "budget-null" -> nested.putNull("budget");
            case "bad-input-hash" -> ((ObjectNode) nested.get("request")).put("inputHash", "0".repeat(64));
            case "run" -> nested.put("runId", "other");
            default -> nested.remove("request");
        }
        assertThatThrownBy(() -> ProtocolCodec.readRecoveryView(view.toString())).isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "null", "noop", "run", "revision", "active", "reason"})
    void finalizedResultMustContainExactlyItsConfirmedTerminal(String corruption) {
        var saved = terminal(active(), new RecoveryDecision("FAILED", "RUN_EXPIRED"));
        var root = (ObjectNode) JSON.readTree(ProtocolCodec.write(new RecoveryResult("1.0", RecoveryResult.Outcome.FINALIZED, "run", 8, saved)));
        switch (corruption) {
            case "missing" -> root.remove("committed");
            case "null" -> root.putNull("committed");
            case "noop" -> root.put("outcome", "NOOP");
            case "run" -> root.put("runId", "other");
            case "revision" -> root.put("observedRevision", 7);
            case "active" -> ((ObjectNode) root.get("committed")).put("status", "RUNNING");
            default -> ((ObjectNode) root.get("committed")).remove("reasonCode");
        }
        assertThatThrownBy(() -> ProtocolCodec.readRecoveryResult(root.toString())).isInstanceOf(RuntimeException.class);
    }
}
