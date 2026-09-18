package io.nebula.examples.agent.support;

import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 示例用的文件持久效果存储；每次写入使用进程间文件锁和原子替换。 */
public final class LocalToolEffectStore implements ToolEffectStore {
    private final Path directory;
    private final Path lockFile;

    public LocalToolEffectStore(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
        this.lockFile = this.directory.resolve("effects.lock");
        try {
            Files.createDirectories(this.directory);
            if (Files.isSymbolicLink(this.directory) || Files.isSymbolicLink(this.lockFile)) {
                throw new IllegalStateException("EFFECT_STORE_SYMLINK_DENIED");
            }
        }
        catch (IOException failure) { throw new IllegalStateException("EFFECT_STORE_UNAVAILABLE", failure); }
    }

    @Override
    public ToolEffectPrepareResult prepare(ToolEffectOwnerKey owner, ToolEffectIntent intent) {
        requireOwner(owner, intent.ownerDigest());
        return locked(() -> {
            var existing = read(intent.operationId());
            if (existing.isPresent()) {
                ToolEffectRecord record = existing.get(); requireOwner(owner, record.ownerDigest());
                if (!sameIdentity(intent, record) || !record.inputDigest().equals(intent.inputDigest())) {
                    throw new IllegalArgumentException("EFFECT_DIGEST_CONFLICT");
                }
                return new ToolEffectPrepareResult(record, false);
            }
            ToolEffectRecord prepared = intent.prepared();
            write(prepared); return new ToolEffectPrepareResult(prepared, true);
        });
    }

    @Override
    public ToolEffectRecord compareAndSet(ToolEffectOwnerKey owner, ToolEffectRecord expected, ToolEffectRecord update) {
        requireOwner(owner, expected.ownerDigest()); requireOwner(owner, update.ownerDigest());
        if (!sameIdentity(expected, update) || update.revision() != expected.revision() + 1) {
            throw new IllegalArgumentException("INVALID_EFFECT_CAS");
        }
        if (!expected.transition(update.state(), update.observedHash(), update.updatedAt(), update.reasonCode()).equals(update)) {
            throw new IllegalArgumentException("INVALID_EFFECT_TRANSITION");
        }
        return locked(() -> {
            ToolEffectRecord current = read(expected.operationId()).orElseThrow(() -> new IllegalStateException("EFFECT_NOT_FOUND"));
            requireOwner(owner, current.ownerDigest());
            if (!current.equals(expected)) throw new IllegalStateException("EFFECT_CAS_CONFLICT");
            write(update); return update;
        });
    }

    @Override
    public Optional<ToolEffectRecord> findByOperationId(ToolEffectOwnerKey owner, String operationId) {
        return locked(() -> read(operationId).filter(record -> record.ownerDigest().equals(owner.digest())));
    }

    @Override
    public List<ToolEffectRecord> findByRunId(ToolEffectOwnerKey owner, String runId) {
        return locked(() -> {
            var result = new ArrayList<ToolEffectRecord>();
            try (var files = Files.list(directory)) {
                for (Path path : files.filter(value -> value.getFileName().toString().endsWith(".json")).toList()) {
                    ToolEffectRecord record = decode(Files.readString(path, StandardCharsets.UTF_8));
                    if (record.ownerDigest().equals(owner.digest()) && record.runId().equals(runId)) result.add(record);
                }
            }
            result.sort(Comparator.comparing(ToolEffectRecord::operationId));
            return List.copyOf(result);
        });
    }

    private Optional<ToolEffectRecord> read(String operationId) throws IOException {
        Path path = path(operationId);
        if (!Files.exists(path)) return Optional.empty();
        return Optional.of(decode(Files.readString(path, StandardCharsets.UTF_8)));
    }

    private void write(ToolEffectRecord record) throws IOException {
        Path target = path(record.operationId());
        Path temporary = Files.createTempFile(directory, ".effect-", ".tmp");
        try {
            byte[] bytes = ProtocolJson.write(encode(record)).getBytes(StandardCharsets.UTF_8);
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) output.write(buffer);
                output.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private Path path(String operationId) {
        if (operationId == null || !operationId.matches("[A-Za-z0-9._-]{1,128}")) throw new IllegalArgumentException("INVALID_OPERATION_ID");
        return directory.resolve(operationId + ".json");
    }

    private <T> T locked(IoSupplier<T> action) {
        if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(lockFile)) {
            throw new IllegalStateException("EFFECT_STORE_SYMLINK_DENIED");
        }
        try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            return action.get();
        } catch (IOException failure) { throw new IllegalStateException("EFFECT_STORE_UNAVAILABLE", failure); }
    }

    private static void requireOwner(ToolEffectOwnerKey owner, String digest) {
        if (!owner.digest().equals(digest)) throw new IllegalArgumentException("EFFECT_OWNER_MISMATCH");
    }

    private static boolean sameIdentity(ToolEffectIntent intent, ToolEffectRecord record) {
        return intent.ownerDigest().equals(record.ownerDigest()) && intent.operationId().equals(record.operationId())
                && intent.runId().equals(record.runId()) && intent.toolId().equals(record.toolId())
                && intent.targetRef().equals(record.targetRef()) && intent.inputDigest().equals(record.inputDigest())
                && intent.beforeHash().equals(record.beforeHash()) && intent.intendedAfterHash().equals(record.intendedAfterHash());
    }

    private static boolean sameIdentity(ToolEffectRecord first, ToolEffectRecord second) {
        return first.ownerDigest().equals(second.ownerDigest()) && first.operationId().equals(second.operationId())
                && first.runId().equals(second.runId()) && first.toolId().equals(second.toolId())
                && first.targetRef().equals(second.targetRef()) && first.inputDigest().equals(second.inputDigest())
                && first.beforeHash().equals(second.beforeHash()) && first.intendedAfterHash().equals(second.intendedAfterHash());
    }

    private static Map<String, Object> encode(ToolEffectRecord record) {
        var value = new LinkedHashMap<String, Object>();
        value.put("schemaVersion", record.schemaVersion()); value.put("ownerDigest", record.ownerDigest());
        value.put("operationId", record.operationId()); value.put("runId", record.runId()); value.put("toolId", record.toolId());
        value.put("targetRef", record.targetRef()); value.put("inputDigest", record.inputDigest());
        value.put("beforeHash", record.beforeHash()); value.put("intendedAfterHash", record.intendedAfterHash());
        if (record.observedHash() != null) value.put("observedHash", record.observedHash());
        value.put("state", record.state().name()); value.put("revision", record.revision()); value.put("updatedAt", record.updatedAt());
        if (record.reasonCode() != null) value.put("reasonCode", record.reasonCode());
        return value;
    }

    private static ToolEffectRecord decode(String raw) {
        Map<String, Object> value = ProtocolJson.readObject(raw);
        return new ToolEffectRecord(String.valueOf(value.get("schemaVersion")), String.valueOf(value.get("ownerDigest")),
                String.valueOf(value.get("operationId")), String.valueOf(value.get("runId")), String.valueOf(value.get("toolId")),
                String.valueOf(value.get("targetRef")), String.valueOf(value.get("inputDigest")), String.valueOf(value.get("beforeHash")),
                String.valueOf(value.get("intendedAfterHash")), value.get("observedHash") == null ? null : String.valueOf(value.get("observedHash")),
                ToolEffectState.valueOf(String.valueOf(value.get("state"))), ((Number) value.get("revision")).longValue(),
                String.valueOf(value.get("updatedAt")), value.get("reasonCode") == null ? null : String.valueOf(value.get("reasonCode")));
    }

    @FunctionalInterface private interface IoSupplier<T> { T get() throws IOException; }
}
