package io.nebula.ai.agent.recovery;

import io.nebula.ai.agent.api.*;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.event.RunEventChannel;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import static io.nebula.ai.agent.recovery.RecoveryTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultAgentRunRecoveryTest {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(tools.jackson.databind.cfg.JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final RecoveryDecision PARTIAL = new RecoveryDecision("PARTIAL", "RUN_EXPIRED");

    @ParameterizedTest
    @CsvSource({"true,true,FINALIZED", "true,false,NOOP", "false,true,NOOP", "false,false,NOOP"})
    void bothLeaseAndDeadlineMustExpireAgainstDatabaseTime(boolean leaseExpired, boolean deadlineExpired, String outcome) {
        try (var f = new Fixture()) {
            f.store.saved = snapshot("RUNNING", 7, leaseExpired ? NOW : FUTURE, deadlineExpired ? NOW : FUTURE, List.of(artifact()));
            assertThat(f.run().outcome().name()).isEqualTo(outcome);
            assertThat(f.decisions).isEqualTo(outcome.equals("FINALIZED") ? 1 : 0);
            assertThat(f.store.commits).isEqualTo(f.decisions);
            assertThat(f.context.budget().snapshot().models()).isZero();
            assertThat(f.context.budget().snapshot().remote()).isZero();
        }
    }

    @Test void crashAfterInitialBeginCanBeFinalizedWithoutStartingTheRun() {
        try (var f = new Fixture()) {
            f.store.saved = snapshot("CREATED", 0, PAST, PAST, List.of(artifact()));
            var result = f.runtime().markExpired("run", 0, f.context);
            assertThat(result.committed().revision()).isEqualTo(1);
            assertThat(result.committed().status()).isEqualTo("PARTIAL");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED"})
    void terminalRunsAreNoopsBeforeVersionResolutionOrWrites(String status) {
        try (var f = new Fixture()) {
            f.store.saved = snapshot(status, 7, PAST, PAST, List.of(artifact()));
            assertThat(f.run().outcome()).isEqualTo(RecoveryResult.Outcome.NOOP);
            assertThat(f.resolutions).isZero(); assertThat(f.store.commits).isZero(); assertThat(f.events).isEmpty();
        }
    }

    @Test void staleRevisionAndUntrustedIdentityCannotInvokeThePolicy() {
        try (var f = new Fixture(); var other = context("run", "other"); var wrongRun = context("other", "user")) {
            assertThat(f.runtime().markExpired("run", 6, f.context).outcome()).isEqualTo(RecoveryResult.Outcome.CONFLICT);
            assertThatThrownBy(() -> f.runtime().markExpired("run", 7, other)).isInstanceOf(SecurityException.class);
            int reads = f.store.reads;
            assertThatThrownBy(() -> f.runtime().markExpired("run", 7, wrongRun)).hasMessage("RECOVERY_IDENTITY_MISMATCH");
            assertThat(f.store.reads).isEqualTo(reads);
            assertThat(f.resolutions).isZero(); assertThat(f.store.commits).isZero();
        }
    }

    @Test void recoveryPreservesEveryPreviouslyCommittedFactVersionAndBudget() {
        try (var f = new Fixture()) {
            var original = f.store.saved;
            f.context.cancellation().cancel();
            var result = f.run();
            assertThat(result.committed()).isEqualTo(terminal(original, PARTIAL));
            assertThat(result.committed().budget()).isEqualTo(original.budget());
            assertThat(f.resolvedVersion).isEqualTo(original.policy());
            assertThat(ProtocolCodec.write(result)).contains("25.0000000000000001", "\"unknown\":null", "\"unverified\":null");
            assertThat(f.events).containsExactly(f.store.event);
            assertThat(f.events.getFirst().sequence()).isGreaterThan(7 * EventPosition.SEQUENCE_BLOCK + 999);
            assertThat(f.run().outcome()).isEqualTo(RecoveryResult.Outcome.NOOP);
            assertThat(f.decisions).isEqualTo(1); assertThat(f.store.commits).isEqualTo(1);
        }
    }

    @Test void unavailableOriginalPolicyFailsWithoutDiscardingOrReinterpretingOldArtifacts() {
        try (var f = new Fixture()) {
            var original = f.store.saved; f.policy = Optional.empty();
            assertThat(f.run().committed()).isEqualTo(terminal(original, new RecoveryDecision("FAILED", "POLICY_VERSION_UNAVAILABLE")));
            assertThat(f.decisions).isZero();
        }
    }

    @Test void policyRegistryOutageIsNotMisreportedAsAnUnavailableVersion() {
        try (var f = new Fixture()) {
            f.resolverFailure = true;
            assertThatThrownBy(f::run).hasMessage("REGISTRY_UNAVAILABLE");
            assertThat(f.store.commits).isZero(); assertThat(f.events).isEmpty();
        }
    }

    @ParameterizedTest @ValueSource(strings = {"null", "exception", "no-artifact", "only-receipt"})
    void invalidOrEmptyBusinessMinimumCannotBecomePartial(String mode) {
        try (var f = new Fixture()) {
            switch (mode) {
                case "null" -> f.policy = Optional.of(view -> null);
                case "exception" -> f.policy = Optional.of(view -> { throw new IllegalArgumentException("OLD_STATE_INVALID"); });
                case "no-artifact" -> f.store.saved = snapshot("RUNNING", 7, PAST, PAST, List.of());
                case "only-receipt" -> f.store.saved = snapshot("RUNNING", 7, PAST, PAST,
                        List.of(RuntimeArtifacts.rejection(List.of("INVALID_PROPOSAL"), 1, f.context)));
            }
            var result = f.run();
            assertThat(result.committed().status()).isEqualTo("FAILED");
            assertThat(result.committed().reasonCode()).isEqualTo(mode.equals("null") || mode.equals("exception")
                    ? "RECOVERY_POLICY_INVALID" : "RECOVERY_ARTIFACT_REQUIRED");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"lease", "revision", "terminal"})
    void storageRechecksRenewalRevisionAndTerminalStateWithinItsTransaction(String race) {
        try (var f = new Fixture()) {
            f.store.beforeCommit = store -> store.saved = switch (race) {
                case "lease" -> snapshot("RUNNING", 7, FUTURE, PAST, List.of(artifact()));
                case "revision" -> snapshot("RUNNING", 8, PAST, PAST, List.of(artifact()));
                default -> snapshot("CANCELLED", 7, PAST, PAST, List.of(artifact()));
            };
            assertThat(f.run().outcome()).isEqualTo(RecoveryResult.Outcome.CONFLICT);
            assertThat(f.events).isEmpty(); assertThat(f.store.event).isNull();
        }
    }

    @Test void lostCommitAcknowledgementIsReadBackWithoutRepeatingPolicyOrWrite() {
        try (var f = new Fixture()) {
            f.store.loseAck = true;
            assertThat(f.run().outcome()).isEqualTo(RecoveryResult.Outcome.FINALIZED);
            assertThat(f.decisions).isEqualTo(1); assertThat(f.store.commits).isEqualTo(1);
            assertThat(f.events).hasSize(1);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"state", "budget", "catalog", "reason", "event", "missing-event", "rollback"})
    void fullSnapshotAndEventMustAgreeNotJustStatusAndRevision(String corruption) {
        try (var f = new Fixture()) {
            if (corruption.equals("event")) f.store.afterCommit = store -> store.event = RunEventChannel.committedEvent("run", 8, "FAILED");
            else if (corruption.equals("missing-event")) f.store.afterCommit = store -> store.event = null;
            else if (corruption.equals("rollback")) f.store.rollback = true;
            else f.store.afterCommit = store -> store.saved = mutate(store.saved, root -> {
                switch (corruption) {
                    case "state" -> ((ObjectNode) root.get("state")).put("amount", 25);
                    case "budget" -> ((ObjectNode) root.at("/budget/counters")).put("chargedTokens", 322);
                    case "catalog" -> ((ObjectNode) root.at("/catalog/0")).put("wireName", "different_wire");
                    default -> root.put("reasonCode", "DIFFERENT_REASON");
                }
                return root;
            });
            assertThat(f.run().outcome()).isEqualTo(RecoveryResult.Outcome.CONFLICT);
            assertThat(f.events).isEmpty(); assertThat(f.store.commits).isEqualTo(1);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"rollback", "read-failure", "tampered"})
    void uncertainCommitWithoutMatchingReadbackNeverPublishesSuccess(String failure) {
        try (var f = new Fixture()) {
            f.store.loseAck = true;
            if (failure.equals("rollback")) f.store.rollback = true;
            if (failure.equals("read-failure")) f.store.failReadback = true;
            if (failure.equals("tampered")) f.store.afterCommit = store -> store.saved = mutate(store.saved, root -> root.put("reasonCode", "OTHER"));
            assertThatThrownBy(f::run).isInstanceOf(AgentStorageException.class).hasMessage("RECOVERY_COMMIT_UNCONFIRMED");
            assertThat(f.events).isEmpty(); assertThat(f.store.commits).isEqualTo(1); assertThat(f.decisions).isEqualTo(1);
        }
    }

    @Test void failedEventDeliveryDoesNotInvalidateCommittedRecovery() {
        try (var f = new Fixture()) {
            f.sinkFailure = true;
            assertThat(f.run().outcome()).isEqualTo(RecoveryResult.Outcome.FINALIZED);
            assertThat(f.deliveries).containsExactly(RunEventChannel.Delivery.FAILED);
            assertThat(f.store.saved.status()).isEqualTo("PARTIAL");
        }
    }

    private static AgentRunSnapshot mutate(AgentRunSnapshot value, UnaryOperator<ObjectNode> change) {
        var original = (ObjectNode) JSON.readTree(ProtocolCodec.write(value));
        assertThat(ProtocolCodec.readSnapshot(original.toString())).isEqualTo(value);
        return ProtocolCodec.readSnapshot(change.apply(original).toString());
    }

    private static final class Fixture implements AutoCloseable {
        final SourceExecutionPool pool = new SourceExecutionPool(2, 8);
        final AgentExecutionContext context = context("run", "user");
        final MemoryStore store = new MemoryStore();
        final List<AgentEvent> events = new CopyOnWriteArrayList<>();
        final List<RunEventChannel.Delivery> deliveries = new CopyOnWriteArrayList<>();
        Optional<AgentRecoveryPolicy> policy = Optional.of(view -> PARTIAL);
        int resolutions, decisions;
        boolean resolverFailure, sinkFailure;
        TaskPolicyVersion resolvedVersion;

        DefaultAgentRunRecovery runtime() {
            return new DefaultAgentRunRecovery(store, version -> {
                resolutions++; resolvedVersion = version;
                if (resolverFailure) throw new IllegalStateException("REGISTRY_UNAVAILABLE");
                return policy.map(delegate -> view -> { decisions++; return delegate.finish(view); });
            }, pool, event -> {
                assertThat(event).isEqualTo(store.event);
                if (sinkFailure) throw new IllegalStateException("SINK_FAILED");
                events.add(event);
            }, (event, outcome) -> deliveries.add(outcome), Duration.ofSeconds(1));
        }

        RecoveryResult run() { return runtime().markExpired("run", 7, context); }
        @Override public void close() { context.close(); pool.close(); }
    }

    /** 显式事务契约替身；不代表实际数据库授权、锁或进程中断已验收。 */
    private static final class MemoryStore implements AgentRecoveryStore {
        volatile AgentRunSnapshot saved = active();
        volatile AgentEvent event;
        int reads, commits;
        boolean loseAck, rollback, failReadback;
        Consumer<MemoryStore> beforeCommit = ignored -> { };
        Consumer<MemoryStore> afterCommit = ignored -> { };

        private void authorize(AgentExecutionContext context) {
            if (!context.identity().userRef().equals("user")) throw new SecurityException("RECOVERY_DENIED");
        }

        @Override public synchronized RecoveryView loadForRecovery(String id, AgentExecutionContext context) {
            authorize(context); reads++;
            if (commits > 0 && failReadback) throw new IllegalStateException("READ_UNAVAILABLE");
            return ProtocolCodec.readRecoveryView(ProtocolCodec.write(new RecoveryView("1.0", saved, NOW)));
        }

        @Override public synchronized boolean commitExpired(RecoveryView expected, RecoveryDecision decision, AgentEvent next, AgentExecutionContext context) {
            authorize(context); commits++; beforeCommit.accept(this);
            var current = new RecoveryView("1.0", saved, NOW);
            if (!current.active() || !current.expired() || !ProtocolCodec.fingerprint(saved).equals(ProtocolCodec.fingerprint(expected.snapshot()))) return false;
            if (!rollback) { saved = terminal(saved, decision); event = next; }
            afterCommit.accept(this);
            if (loseAck) throw new IllegalStateException("ACK_LOST");
            return true;
        }

        @Override public synchronized AgentEvent committedEvent(String id, AgentExecutionContext context) { authorize(context); return event; }
    }
}
