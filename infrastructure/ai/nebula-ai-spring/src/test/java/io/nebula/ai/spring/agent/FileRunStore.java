package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.api.AgentRecoveryStore;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 仅测试用文件存储：父子两个 JVM 共享同一目录，用于验证真实进程中断后的恢复。
 * 快照与事件写在同一文件并以原子改名替换，模拟「同一事务」；数据库观察时间由构造方提供。
 * 不代表任何生产持久化实现，也绝不由自动配置选择。
 */
final class FileRunStore implements AgentRunStore, AgentRecoveryStore {
    record Stored(AgentRunSnapshot snapshot, AgentEvent event) { }

    private final Path file;
    private final Supplier<String> observedAt;
    int commits; int recoveryCommits;

    FileRunStore(Path dir, Supplier<String> observedAt) { this.file = dir.resolve("run.jsonl"); this.observedAt = observedAt; }

    @Override public synchronized BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial, AgentExecutionContext context) {
        var current = read();
        if (current.isPresent()) return new BeginRunResult(BeginRunResult.Status.EXISTING, current.get().snapshot());
        write(initial, null);
        return new BeginRunResult(BeginRunResult.Status.CREATED, read().orElseThrow().snapshot());
    }

    @Override public synchronized CommitResult commit(String runId, long expectedRevision, AgentRunSnapshot next, AgentExecutionContext context) {
        var current = read().orElseThrow().snapshot();
        if (current.revision() != expectedRevision || !current.runId().equals(runId)) return new CommitResult(CommitResult.Status.CONFLICT, current);
        write(next, null); commits++;
        return new CommitResult(CommitResult.Status.COMMITTED, read().orElseThrow().snapshot());
    }

    @Override public synchronized Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) { return read().map(Stored::snapshot); }

    @Override public synchronized RecoveryView loadForRecovery(String runId, AgentExecutionContext context) {
        return new RecoveryView("1.0", read().orElseThrow().snapshot(), observedAt.get());
    }

    @Override public synchronized boolean commitExpired(RecoveryView expected, RecoveryDecision decision, AgentEvent event, AgentExecutionContext context) {
        recoveryCommits++;
        var current = new RecoveryView("1.0", read().orElseThrow().snapshot(), observedAt.get());
        if (!current.active() || !current.expired()
                || !ProtocolCodec.fingerprint(current.snapshot()).equals(ProtocolCodec.fingerprint(expected.snapshot()))) return false;
        var before = current.snapshot();
        long revision = before.revision() + 1;
        write(new AgentRunSnapshot(before.schemaVersion(), before.runId(), revision, decision.status(), before.request(), before.policy(),
                before.catalog(), before.budget(), before.phase(), before.state(), before.artifacts(), before.entities(),
                before.leaseUntil(), before.runDeadline(), revision * EventPosition.SEQUENCE_BLOCK, decision.reasonCode()), event);
        return true;
    }

    @Override public synchronized AgentEvent committedEvent(String runId, AgentExecutionContext context) { return read().map(Stored::event).orElse(null); }

    synchronized Optional<Stored> read() {
        try {
            if (!Files.exists(file)) return Optional.empty();
            List<String> lines = Files.readAllLines(file);
            var snapshot = ProtocolCodec.readSnapshot(lines.get(0));
            var event = lines.size() > 1 && !lines.get(1).isBlank() ? ProtocolCodec.readEvent(lines.get(1)) : null;
            return Optional.of(new Stored(snapshot, event));
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private void write(AgentRunSnapshot snapshot, AgentEvent event) {
        String body = line(ProtocolCodec.write(snapshot)) + "\n" + (event == null ? "" : line(ProtocolCodec.write(event))) + "\n";
        try {
            var tmp = file.resolveSibling("run.tmp");
            Files.writeString(tmp, body);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private static String line(String json) {
        if (json.contains("\n")) throw new IllegalStateException("MULTILINE_JSON");
        return json;
    }
}
