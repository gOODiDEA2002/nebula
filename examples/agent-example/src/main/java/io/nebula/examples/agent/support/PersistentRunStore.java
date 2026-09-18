package io.nebula.examples.agent.support;

import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.ToolEffectOwnerKey;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** CLI 使用的本地 JSON CAS 运行存储，可由新进程读取已确认快照。 */
public final class PersistentRunStore implements AgentRunStore {
    private final Path directory;
    private final Path lock;

    public PersistentRunStore(Path stateDirectory) {
        directory = stateDirectory.resolve("runs").toAbsolutePath().normalize();
        lock = stateDirectory.resolve("runs.lock").toAbsolutePath().normalize();
        try { Files.createDirectories(directory); }
        catch (IOException failure) { throw new IllegalStateException("RUN_STORE_UNAVAILABLE", failure); }
    }

    @Override public BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial, AgentExecutionContext context) {
        requireIdentity(request.runId(), context);
        return locked(() -> {
            Optional<Entry> existing = read(request.runId());
            if (existing.isPresent()) {
                requireOwner(existing.get(), context);
                return new BeginRunResult(BeginRunResult.Status.EXISTING, existing.get().snapshot());
            }
            Entry entry = new Entry(ToolEffectOwnerKey.from(context.identity()).digest(), context.executionId(), roundTrip(initial));
            write(request.runId(), entry);
            return new BeginRunResult(BeginRunResult.Status.CREATED, entry.snapshot());
        });
    }

    @Override public CommitResult commit(String runId, long expectedRevision, AgentRunSnapshot snapshot, AgentExecutionContext context) {
        requireIdentity(runId, context);
        return locked(() -> {
            Optional<Entry> optional = read(runId);
            if (optional.isEmpty()) return new CommitResult(CommitResult.Status.CONFLICT, null);
            Entry current = optional.get(); requireOwner(current, context);
            if (!current.executionId().equals(context.executionId())) return new CommitResult(CommitResult.Status.CONFLICT, current.snapshot());
            if (current.snapshot().revision() == snapshot.revision()) return new CommitResult(CommitResult.Status.ALREADY_COMMITTED, current.snapshot());
            if (current.snapshot().revision() != expectedRevision) return new CommitResult(CommitResult.Status.CONFLICT, current.snapshot());
            Entry updated = new Entry(current.ownerDigest(), current.executionId(), roundTrip(snapshot));
            write(runId, updated); return new CommitResult(CommitResult.Status.COMMITTED, updated.snapshot());
        });
    }

    @Override public Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) {
        requireIdentity(runId, context);
        return locked(() -> read(runId).map(entry -> { requireOwner(entry, context); return entry.snapshot(); }));
    }

    public void markLatest(String runId) {
        if (!runId.matches("[A-Za-z0-9._-]{1,128}")) throw new IllegalArgumentException("INVALID_RUN_ID");
        locked(() -> { atomicWrite(directory.getParent().resolve("latest-run.id"), runId.getBytes(StandardCharsets.UTF_8)); return null; });
    }

    public Optional<String> latestRunId() {
        Path latest = directory.getParent().resolve("latest-run.id");
        try { return Files.exists(latest) ? Optional.of(Files.readString(latest, StandardCharsets.UTF_8).trim()) : Optional.empty(); }
        catch (IOException failure) { throw new IllegalStateException("RUN_STORE_UNAVAILABLE", failure); }
    }

    public AgentRunSnapshot loadUnscopedForInspection(String runId) {
        return locked(() -> read(runId).orElseThrow(() -> new IllegalStateException("RUN_NOT_FOUND")).snapshot());
    }

    private Optional<Entry> read(String runId) throws IOException {
        Path path = path(runId); if (!Files.exists(path)) return Optional.empty();
        Map<String, Object> envelope = ProtocolJson.readObject(Files.readString(path, StandardCharsets.UTF_8));
        AgentRunSnapshot snapshot = ProtocolCodec.readSnapshot(String.valueOf(envelope.get("snapshot")));
        return Optional.of(new Entry(String.valueOf(envelope.get("ownerDigest")), String.valueOf(envelope.get("executionId")), snapshot));
    }

    private void write(String runId, Entry entry) throws IOException {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ownerDigest", entry.ownerDigest()); envelope.put("executionId", entry.executionId());
        envelope.put("snapshot", ProtocolCodec.write(entry.snapshot()));
        atomicWrite(path(runId), ProtocolJson.write(envelope).getBytes(StandardCharsets.UTF_8));
    }

    private void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".run-", ".tmp");
        try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) output.write(buffer); output.force(true);
        }
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        finally { Files.deleteIfExists(temporary); }
    }

    private Path path(String runId) {
        if (!runId.matches("[A-Za-z0-9._-]{1,128}")) throw new IllegalArgumentException("INVALID_RUN_ID");
        return directory.resolve(runId + ".json");
    }

    private <T> T locked(IoSupplier<T> action) {
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE); var ignored = channel.lock()) {
            return action.get();
        } catch (IOException failure) { throw new IllegalStateException("RUN_STORE_UNAVAILABLE", failure); }
    }
    private static void requireIdentity(String runId, AgentExecutionContext context) {
        if (!context.identity().runId().equals(runId)) throw new IllegalArgumentException("RUN_IDENTITY_MISMATCH");
    }
    private static void requireOwner(Entry entry, AgentExecutionContext context) {
        if (!entry.ownerDigest().equals(ToolEffectOwnerKey.from(context.identity()).digest())) throw new IllegalArgumentException("RUN_OWNER_MISMATCH");
    }
    private static AgentRunSnapshot roundTrip(AgentRunSnapshot snapshot) { return ProtocolCodec.readSnapshot(ProtocolCodec.write(snapshot)); }
    private record Entry(String ownerDigest, String executionId, AgentRunSnapshot snapshot) { }
    @FunctionalInterface private interface IoSupplier<T> { T get() throws IOException; }
}
