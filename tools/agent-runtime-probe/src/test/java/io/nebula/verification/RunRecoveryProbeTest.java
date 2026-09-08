package io.nebula.verification;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static io.nebula.verification.RunRecovery.*;
import static org.assertj.core.api.Assertions.*;

class RunRecoveryProbeTest {
    static final Context OWNER = new Context("app", "owner", "scope");
    static final PolicyKey KEY = new PolicyKey("diagnosis", "1.0", "catalog-v1", "1.0", "1.0", "projection-v1");
    static final String PAST = "2026-09-05T00:00:00Z", NOW = "2026-09-06T00:00:00Z", FUTURE = "2026-09-07T00:00:00Z";
    static View view(String status, long revision, String lease, String deadline, String state, String artifact, String reason) {
        return new View("1.0", "run", revision, status, KEY, "a".repeat(64), state, artifact,
                lease, deadline, NOW, revision * RunEventChannel.SEQUENCE_BLOCK, reason);
    }
    static View original() { return view("RUNNING", 1, PAST, PAST, "{\"input\":\"original\"}", "{\"score\":25.00}", null); }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void bothExpiriesAreRequiredBeforeResolvingOrCallingPolicy(boolean lease, boolean deadline) throws Exception {
        var store = new MemoryStore(view("RUNNING", 1, lease ? PAST : FUTURE, deadline ? PAST : FUTURE, "{}", "{}", null));
        var calls = new AtomicInteger();
        var runtime = new RunRecovery(store, key -> { calls.incrementAndGet(); return Optional.of(v -> new Decision("PARTIAL", "INTERRUPTED")); });
        var result = runtime.markExpired("run", 1, OWNER);
        assertThat(result.outcome()).isEqualTo(lease && deadline ? Outcome.FINALIZED : Outcome.NOOP);
        assertThat(calls.get()).isEqualTo(lease && deadline ? 1 : 0);
        assertThat(store.commits).isEqualTo(calls.get());
    }

    @ParameterizedTest @ValueSource(strings = {"CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED"})
    void terminalReadDoesNotResolvePolicyOrCommit(String status) throws Exception {
        var store = new MemoryStore(view(status, 1, PAST, PAST, "{}", "{}", "ALREADY_FINISHED"));
        var runtime = new RunRecovery(store, key -> { throw new AssertionError("TERMINAL_POLICY_CALL"); });
        assertThat(runtime.markExpired("run", 0, OWNER).outcome()).isEqualTo(Outcome.NOOP);
        assertThat(store.commits).isZero();
    }

    @Test void conflictAndUnauthorizedReadDoNotInvokePolicy() throws Exception {
        var store = new MemoryStore(original());
        var runtime = new RunRecovery(store, key -> { throw new AssertionError("UNAUTHORIZED_POLICY_CALL"); });
        assertThat(runtime.markExpired("run", 0, OWNER).outcome()).isEqualTo(Outcome.CONFLICT);
        assertThatThrownBy(() -> runtime.markExpired("run", 1, new Context("app", "other", "scope"))).hasMessage("OWNER_DENIED");
        assertThat(store.commits).isZero();
    }

    @Test void unknownPolicyPreservesRawInputsAndArtifactWithoutNewInterpretation() throws Exception {
        var store = new MemoryStore(original()); var raw = store.value;
        var result = new RunRecovery(store, key -> Optional.empty()).markExpired("run", 1, OWNER);
        assertThat(result.outcome()).isEqualTo(Outcome.FINALIZED);
        assertThat(result.committed().status()).isEqualTo("FAILED");
        assertThat(result.committed().reasonCode()).isEqualTo("POLICY_VERSION_UNAVAILABLE");
        assertThat(result.committed().stateJson()).isEqualTo(raw.stateJson());
        assertThat(result.committed().artifactJson()).isEqualTo(raw.artifactJson());
        assertThat(result.committed().policy()).isEqualTo(raw.policy());
        assertThat(RecoveryProtocol.readResult(RecoveryProtocol.write(result))).isEqualTo(result);
    }

    @Test void renewalAtFinalCommitCannotBeOverwritten() throws Exception {
        var store = new MemoryStore(original()); store.renewAtCommit = true;
        var runtime = new RunRecovery(store, key -> Optional.of(v -> new Decision("PARTIAL", "INTERRUPTED")));
        assertThat(runtime.markExpired("run", 1, OWNER).outcome()).isEqualTo(Outcome.CONFLICT);
        assertThat(store.value.status()).isEqualTo("RUNNING");
        assertThat(store.value.revision()).isEqualTo(1);
        assertThat(store.value.leaseUntil()).isEqualTo(FUTURE);
        assertThat(store.commits).isZero();
    }

    @Test void lostAcknowledgementReadsSameCommitWithoutRepeatingPolicy() throws Exception {
        var store = new MemoryStore(original()); store.loseAck = true; var calls = new AtomicInteger();
        var runtime = new RunRecovery(store, key -> Optional.of(v -> { calls.incrementAndGet(); return new Decision("PARTIAL", "INTERRUPTED"); }));
        var result = runtime.markExpired("run", 1, OWNER);
        assertThat(result.outcome()).isEqualTo(Outcome.FINALIZED);
        assertThat(runtime.markExpired("run", 1, OWNER).outcome()).isEqualTo(Outcome.NOOP);
        assertThat(calls.get()).isEqualTo(1); assertThat(store.commits).isEqualTo(1);
    }

    @ParameterizedTest @ValueSource(strings = {"rollback", "readFailure", "differentPayload", "differentReason", "differentEvent"})
    void uncertainOrDifferentCommitCannotBeAcknowledged(String failure) {
        var store = new MemoryStore(original()); store.failure = failure;
        var runtime = new RunRecovery(store, key -> Optional.of(v -> new Decision("PARTIAL", "INTERRUPTED")));
        if (failure.startsWith("different")) assertThatCode(() -> assertThat(runtime.markExpired("run", 1, OWNER).outcome()).isEqualTo(Outcome.CONFLICT)).doesNotThrowAnyException();
        else assertThatThrownBy(() -> runtime.markExpired("run", 1, OWNER)).hasMessage("RECOVERY_COMMIT_UNCONFIRMED");
        assertThat(store.attempts).isEqualTo(1);
    }

    @Test void noArtifactCannotBeUpgradedToPartial() {
        var store = new MemoryStore(view("RUNNING", 1, PAST, PAST, "{}", null, null));
        assertThatThrownBy(() -> new RunRecovery(store, key -> Optional.of(v -> new Decision("PARTIAL", "INTERRUPTED")))
                .markExpired("run", 1, OWNER)).hasMessage("RECOVERY_ARTIFACT_REQUIRED");
        assertThat(store.attempts).isZero();
    }

    @ParameterizedTest @ValueSource(strings = {"recoveryView", "recoveryResult", "event"})
    void allWireSchemasRejectEveryMissingRequiredFieldAndExtraIdentity(String name) {
        var value = switch (name) {
            case "recoveryView" -> (Object) original();
            case "event" -> RunEventChannel.committedEvent("run", 1, "PARTIAL");
            default -> new Result(Outcome.NOOP, "run", 1, null);
        };
        String raw = RecoveryProtocol.write(value);
        var tree = (ObjectNode) SchemaRegistration.parse(raw);
        for (var field : tree.properties()) {
            if (name.equals("recoveryView") && field.getKey().equals("artifactJson")) continue;
            var missing = tree.deepCopy(); missing.remove(field.getKey());
            assertThatThrownBy(() -> decode(name, missing.toString())).as(name + "/" + field.getKey()).isInstanceOf(RuntimeException.class);
        }
        tree.put("ownerId", "foreign");
        assertThatThrownBy(() -> decode(name, tree.toString())).hasMessage("RECOVERY_SCHEMA_INVALID");
    }

    @ParameterizedTest @ValueSource(strings = {"unknownVersion", "duplicate", "payloadArray", "payloadDuplicate", "nullRequired", "unknownPolicyField", "nonUtc", "badHash"})
    void invalidVersionedViewsFailBeforeUse(String fault) {
        var tree = (ObjectNode) SchemaRegistration.parse(RecoveryProtocol.write(original()));
        switch (fault) {
            case "unknownVersion" -> tree.put("schemaVersion", "2.0");
            case "payloadArray" -> tree.put("stateJson", "[]");
            case "payloadDuplicate" -> tree.put("stateJson", "{\"x\":1,\"x\":2}");
            case "nullRequired" -> tree.putNull("inputHash");
            case "unknownPolicyField" -> ((ObjectNode) tree.get("policy")).put("token", "secret");
            case "nonUtc" -> tree.put("observedAt", "2026-09-06T08:00:00+08:00");
            case "badHash" -> tree.put("inputHash", "Z".repeat(64));
            default -> { }
        }
        String raw = fault.equals("duplicate") ? tree.toString().replaceFirst("\\{", "{\"runId\":\"other\",") : tree.toString();
        assertThatThrownBy(() -> RecoveryProtocol.readView(raw)).isInstanceOf(RuntimeException.class);
    }

    @Test void unpersistedHintsCannotOutrankRecoveredTerminalAndSafeIntegerBoundaryIsEnforced() throws Exception {
        var cursor = new RunEventChannel.Cursor("run");
        cursor.accept(RunEventChannel.committedEvent("run", 1, "RUNNING"));
        var lastHint = new RunEventChannel.Event("1.0", "run", 1, 2 * RunEventChannel.SEQUENCE_BLOCK - 1,
                RunEventChannel.Kind.HINT, null, "UNPERSISTED", null);
        assertThat(cursor.accept(lastHint)).isEqualTo(RunEventChannel.Reception.HINT);
        var terminal = RunEventChannel.committedEvent("run", 2, "PARTIAL");
        assertThat(cursor.accept(terminal)).isEqualTo(RunEventChannel.Reception.LOAD_SNAPSHOT);
        assertThat(cursor.accept(lastHint)).isEqualTo(RunEventChannel.Reception.IGNORED);
        assertThat(RecoveryProtocol.readEvent(RecoveryProtocol.write(terminal))).isEqualTo(terminal);
        assertThat(RunEventChannel.committedEvent("run", RunEventChannel.MAX_REVISION, "FAILED").sequence()).isLessThanOrEqualTo(RunEventChannel.MAX_SEQUENCE);
        assertThatThrownBy(() -> RunEventChannel.committedEvent("run", RunEventChannel.MAX_REVISION + 1, "FAILED")).hasMessage("INVALID_EVENT_POSITION");
        try (var channel = new RunEventChannel("run", 2, e -> { }, (e, outcome) -> { })) {
            channel.restoreAndReplay(RunEventChannel.committedEvent("run", 1, "RUNNING"));
            var sequence = RunEventChannel.class.getDeclaredField("sequence"); sequence.setAccessible(true);
            sequence.setLong(channel, 2 * RunEventChannel.SEQUENCE_BLOCK - 1);
            assertThatThrownBy(() -> channel.hint("OVERFLOW")).hasMessage("INVALID_EVENT_POSITION");
            assertThat(channel.prepareCommit(2, "FAILED")).isEqualTo(RunEventChannel.committedEvent("run", 2, "FAILED"));
        }
    }

    static Object decode(String name, String raw) {
        return switch (name) { case "event" -> RecoveryProtocol.readEvent(raw); case "recoveryView" -> RecoveryProtocol.readView(raw); default -> RecoveryProtocol.readResult(raw); };
    }

    @Test void payloadAndWireByteLimitsRejectBeforeMaterializingUnboundedState() {
        String exact = "{\"x\":\"" + "x".repeat(RecoveryProtocol.MAX_PAYLOAD_BYTES - 8) + "\"}";
        var bounded = view("RUNNING", 0, PAST, PAST, exact, null, null);
        assertThat(RecoveryProtocol.readView(RecoveryProtocol.write(bounded))).isEqualTo(bounded);
        assertThatThrownBy(() -> view("RUNNING", 0, PAST, PAST, exact + " ", null, null)).hasMessage("RECOVERY_PAYLOAD_LIMIT");
        assertThatThrownBy(() -> RecoveryProtocol.readView(" ".repeat(RecoveryProtocol.MAX_ENVELOPE_BYTES + 1))).hasMessage("RECOVERY_ENVELOPE_LIMIT");
    }
    static final class MemoryStore implements Store {
        View value; RunEventChannel.Event event;
        int commits, attempts; boolean loseAck, renewAtCommit; String failure = "";
        MemoryStore(View value) { this.value = value; }
        @Override public View load(String runId, Context context) {
            if (!OWNER.equals(context)) throw new IllegalArgumentException("OWNER_DENIED");
            if (attempts > 0 && failure.equals("readFailure")) throw new IllegalStateException("READ_UNAVAILABLE");
            return RecoveryProtocol.readView(RecoveryProtocol.write(value));
        }
        @Override public boolean commitExpired(View expected, Decision decision, RunEventChannel.Event nextEvent, Context context) throws Exception {
            attempts++;
            if (renewAtCommit) value = view("RUNNING", value.revision(), FUTURE, value.runDeadline(), value.stateJson(), value.artifactJson(), null);
            if (!value.expired() || value.revision() != expected.revision()) return false;
            if (failure.equals("rollback")) throw new java.io.IOException("ROLLBACK");
            value = view(decision.status(), expected.revision() + 1, expected.leaseUntil(), expected.runDeadline(),
                    failure.equals("differentPayload") ? "{\"input\":\"different\"}" : expected.stateJson(), expected.artifactJson(),
                    failure.equals("differentReason") ? "DIFFERENT" : decision.reasonCode());
            event = failure.equals("differentEvent") ? RunEventChannel.committedEvent("run", value.revision(), "FAILED") : nextEvent;
            commits++;
            if (loseAck) throw new java.io.IOException("ACK_LOST");
            return true;
        }
        @Override public RunEventChannel.Event committedEvent(String runId, Context context) { return event; }
    }
}
