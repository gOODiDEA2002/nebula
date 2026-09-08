package io.nebula.verification;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** F0 确定性恢复：没有模型或工具端口；最终过期条件和所有权由同一持久提交口重检。 */
public final class RunRecovery {
    public enum Outcome { FINALIZED, NOOP, CONFLICT }
    public record Context(String applicationId, String ownerId, String scopeRef) {
        public Context { id(applicationId); id(ownerId); id(scopeRef); }
    }
    public record PolicyKey(String taskDefinitionId, String taskDefinitionVersion, String catalogRevision,
                            String stateSchemaVersion, String artifactSchemaVersion, String projectionPolicyVersion) {
        public PolicyKey {
            id(taskDefinitionId); id(taskDefinitionVersion); id(catalogRevision); id(stateSchemaVersion);
            id(artifactSchemaVersion); id(projectionPolicyVersion);
        }
    }
    /** 原始 JSON 仅为受信持久层的只读载荷；已知版本的业务策略负责校验，未知版本不猜字段。 */
    public record View(String schemaVersion, String runId, long revision, String status, PolicyKey policy,
                       String inputHash, String stateJson, String artifactJson, String leaseUntil,
                       String runDeadline, String observedAt, long eventSequence, String reasonCode) {
        public View {
            if (!"1.0".equals(schemaVersion)) throw new IllegalArgumentException("UNSUPPORTED_RECOVERY_VERSION");
            id(runId); Objects.requireNonNull(policy);
            if (revision < 0 || revision > RunEventChannel.MAX_REVISION || !java.util.Set.of(
                    "RUNNING", "CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(status)) {
                throw new IllegalArgumentException("INVALID_RECOVERY_STATE");
            }
            if (eventSequence != revision * RunEventChannel.SEQUENCE_BLOCK) throw new IllegalArgumentException("RECOVERY_EVENT_POSITION");
            if (inputHash == null || !inputHash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("INPUT_HASH_REQUIRED");
            RecoveryProtocol.jsonObject(stateJson);
            if (artifactJson != null) RecoveryProtocol.jsonObject(artifactJson);
            utc(leaseUntil); utc(runDeadline); utc(observedAt);
            if (reasonCode != null) id(reasonCode);
        }
        public boolean expired() {
            var now = Instant.parse(observedAt);
            return !Instant.parse(leaseUntil).isAfter(now) && !Instant.parse(runDeadline).isAfter(now);
        }
    }
    public record Decision(String status, String reasonCode) {
        public Decision {
            if (!java.util.Set.of("PARTIAL", "FAILED").contains(status)) throw new IllegalArgumentException("RECOVERY_TERMINAL_REQUIRED");
            id(reasonCode);
        }
    }
    public record Result(Outcome outcome, String runId, long observedRevision, View committed) {
        public Result {
            Objects.requireNonNull(outcome); id(runId);
            if (observedRevision < 0 || observedRevision > RunEventChannel.MAX_REVISION
                    || (outcome == Outcome.FINALIZED) != (committed != null)) throw new IllegalArgumentException("INVALID_RECOVERY_RESULT");
            if (committed != null && (!committed.runId().equals(runId) || committed.revision() != observedRevision
                    || committed.status().equals("RUNNING") || committed.reasonCode() == null)) throw new IllegalArgumentException("INVALID_RECOVERY_RESULT");
        }
    }
    public interface Store {
        View load(String runId, Context context) throws Exception;
        boolean commitExpired(View expected, Decision decision, RunEventChannel.Event event, Context context) throws Exception;
        RunEventChannel.Event committedEvent(String runId, Context context) throws Exception;
    }
    @FunctionalInterface public interface Policy { Decision finish(View original); }
    @FunctionalInterface public interface Policies { Optional<Policy> resolve(PolicyKey key); }

    private final Store store;
    private final Policies policies;
    public RunRecovery(Store store, Policies policies) {
        this.store = Objects.requireNonNull(store); this.policies = Objects.requireNonNull(policies);
    }

    public Result markExpired(String runId, long expectedRevision, Context context) throws Exception {
        id(runId); Objects.requireNonNull(context);
        if (expectedRevision < 0 || expectedRevision > RunEventChannel.MAX_REVISION) throw new IllegalArgumentException("INVALID_REVISION");
        View before = load(runId, context);
        if (!before.status().equals("RUNNING")) return new Result(Outcome.NOOP, runId, before.revision(), null);
        if (before.revision() != expectedRevision) return new Result(Outcome.CONFLICT, runId, before.revision(), null);
        if (!before.expired()) return new Result(Outcome.NOOP, runId, before.revision(), null);
        Decision decision = policies.resolve(before.policy()).map(policy -> Objects.requireNonNull(policy.finish(before)))
                .orElseGet(() -> new Decision("FAILED", "POLICY_VERSION_UNAVAILABLE"));
        if (decision.status().equals("PARTIAL") && before.artifactJson() == null) throw new IllegalArgumentException("RECOVERY_ARTIFACT_REQUIRED");
        var event = RunEventChannel.committedEvent(runId, Math.addExact(before.revision(), 1), decision.status());
        Exception uncertain = null;
        try { store.commitExpired(before, decision, event, context); }
        catch (Exception error) { uncertain = error; }
        try {
            View after = load(runId, context);
            if (sameCommit(before, after, decision, event) && event.equals(store.committedEvent(runId, context))) {
                return new Result(Outcome.FINALIZED, runId, after.revision(), after);
            }
            if (uncertain == null) return new Result(Outcome.CONFLICT, runId, after.revision(), null);
        } catch (Exception readError) {
            if (uncertain == null) uncertain = readError; else uncertain.addSuppressed(readError);
        }
        throw new IllegalStateException("RECOVERY_COMMIT_UNCONFIRMED", uncertain);
    }

    private View load(String runId, Context context) throws Exception {
        View value = Objects.requireNonNull(store.load(runId, context));
        if (!runId.equals(value.runId())) throw new IllegalArgumentException("RECOVERY_RUN_MISMATCH");
        return value;
    }
    private static boolean sameCommit(View before, View after, Decision decision, RunEventChannel.Event event) {
        return after.revision() == before.revision() + 1 && after.status().equals(decision.status())
                && decision.reasonCode().equals(after.reasonCode()) && after.eventSequence() == event.sequence()
                && before.policy().equals(after.policy()) && before.inputHash().equals(after.inputHash())
                && before.stateJson().equals(after.stateJson()) && Objects.equals(before.artifactJson(), after.artifactJson())
                && before.leaseUntil().equals(after.leaseUntil()) && before.runDeadline().equals(after.runDeadline());
    }
    static void id(String value) {
        if (value == null || value.isBlank() || value.length() > 128) throw new IllegalArgumentException("RECOVERY_ID_REQUIRED");
    }
    private static void utc(String value) {
        if (value == null || !value.endsWith("Z")) throw new IllegalArgumentException("UTC_REQUIRED");
        Instant.parse(value);
    }
}
