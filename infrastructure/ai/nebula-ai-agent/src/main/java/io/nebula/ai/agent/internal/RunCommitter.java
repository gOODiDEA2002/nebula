package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.event.RunEventChannel;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import java.util.Objects;

/** 串行提交协调；确认不确定只读回同一摘要，不重新调用模型或工具。 */
public final class RunCommitter {
    private final AgentRunStore store;
    private final AgentExecutionContext context;
    private final RunEventChannel events;
    private final AgentMetrics metrics;
    private AgentRunSnapshot confirmed;

    public RunCommitter(AgentRunStore store, AgentExecutionContext context, RunEventChannel events, AgentRunSnapshot initial) {
        this(store, context, events, initial, NoopAgentMetrics.INSTANCE);
    }

    public RunCommitter(AgentRunStore store, AgentExecutionContext context, RunEventChannel events, AgentRunSnapshot initial,
                        AgentMetrics metrics) {
        this.store = Objects.requireNonNull(store); this.context = Objects.requireNonNull(context);
        this.events = Objects.requireNonNull(events); this.confirmed = Objects.requireNonNull(initial);
        this.metrics = Objects.requireNonNull(metrics);
    }

    public AgentRunSnapshot confirmed() { return confirmed; }

    public AgentRunSnapshot commit(AgentRunSnapshot next) {
        long started = System.nanoTime();
        try {
            var stored = persist(next);
            metrics.recordCommit("COMMITTED", System.nanoTime() - started);
            return stored;
        } catch (AgentStorageException storage) {
            metrics.recordCommit(outcome(storage.getMessage()), System.nanoTime() - started);
            throw storage;
        } catch (IllegalStateException budget) {
            if ("COMMIT_DEADLINE".equals(budget.getMessage())) {
                metrics.recordBudgetRejection(AgentMetrics.Stage.COMMIT, "COMMIT_DEADLINE");
                metrics.recordCommit("COMMIT_DEADLINE", System.nanoTime() - started);
            }
            throw budget;
        }
    }

    private static String outcome(String code) {
        return switch (code == null ? "" : code) {
            case "COMMIT_CONFLICT" -> "CONFLICT";
            case "COMMIT_ACK_MISMATCH" -> "ACK_MISMATCH";
            case "COMMIT_POSITION_MISMATCH" -> "POSITION_MISMATCH";
            default -> "UNCONFIRMED";
        };
    }

    private AgentRunSnapshot persist(AgentRunSnapshot next) {
        context.budget().requireCommitTime();
        if (!next.runId().equals(confirmed.runId()) || next.revision() != confirmed.revision() + 1) {
            throw new AgentStorageException("COMMIT_POSITION_MISMATCH");
        }
        String digest = ProtocolCodec.fingerprint(next);
        var event = events.prepareCommit(next.revision(), next.status());
        AgentRunSnapshot stored;
        try {
            var result = Objects.requireNonNull(store.commit(next.runId(), confirmed.revision(), next, context));
            if (result.status() == CommitResult.Status.CONFLICT) throw new AgentStorageException("COMMIT_CONFLICT");
            stored = result.snapshot();
            requireSame(digest, stored);
        } catch (AgentStorageException conflict) {
            throw conflict;
        } catch (RuntimeException uncertain) {
            try {
                stored = store.load(next.runId(), context).orElseThrow(() -> new AgentStorageException("COMMIT_MISSING"));
                requireSame(digest, stored);
            } catch (RuntimeException readFailure) {
                throw new AgentStorageException("STORAGE_UNCONFIRMED", readFailure);
            }
        }
        confirmed = stored;
        events.confirm(event);
        return stored;
    }

    private void requireSame(String digest, AgentRunSnapshot stored) {
        if (stored == null || !digest.equals(ProtocolCodec.fingerprint(stored))) throw new AgentStorageException("COMMIT_ACK_MISMATCH");
    }
}
