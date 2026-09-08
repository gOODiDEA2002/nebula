package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.budget.ExecutionBudget;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;

/** 仅测试用尝试账本：每条记录同步落盘，opened 返回即代表已持久化；供父进程在子进程被杀后读取。 */
final class FileAttemptLedger implements AgentAttemptLedger {
    record Entry(String kind, String attemptId, long tokens, String basis) {
        static Entry parse(String line) {
            var parts = line.split("\t");
            return new Entry(parts[0], parts[1], Long.parseLong(parts[2]), parts.length > 3 ? parts[3] : null);
        }
    }

    private final Path file;

    FileAttemptLedger(Path dir) { this.file = dir.resolve("ledger.tsv"); }

    @Override public void opened(Attempt attempt) { append("OPENED\t" + attempt.attemptId() + "\t" + attempt.tokenUpperBound()); }

    @Override public void settled(Attempt attempt, ExecutionBudget.Settlement settlement, Instant settledAt) {
        append("SETTLED\t" + attempt.attemptId() + "\t" + settlement.chargedTokens() + "\t" + settlement.basis());
    }

    private void append(String line) {
        try {
            Files.writeString(file, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    static List<Entry> read(Path dir) {
        try { return Files.readAllLines(dir.resolve("ledger.tsv")).stream().filter(l -> !l.isBlank()).map(Entry::parse).toList(); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }
}
