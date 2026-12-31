package io.nebula.examples.agent.support;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.concurrent.Callable;

/** 示例独占工作区，只授权 integration-guide.md。 */
public final class ExampleWorkspace {
    public static final String DOCUMENT = "integration-guide.md";
    public static final int MAX_BYTES = 64 * 1024;

    private final Path session;
    private final Path workspace;
    private final Path document;
    private final Path state;
    private final ThreadLocal<Boolean> lockHeld = ThreadLocal.withInitial(() -> false);

    private ExampleWorkspace(Path session) {
        this.session = session;
        this.workspace = session.resolve("workspace");
        this.document = workspace.resolve(DOCUMENT);
        this.state = session.resolve("state");
    }

    public static ExampleWorkspace initialize(Path root, String sessionId) {
        requireSessionId(sessionId);
        Path session = root.toAbsolutePath().normalize().resolve(sessionId);
        try {
            Files.createDirectories(root.toAbsolutePath().normalize());
            Files.createDirectory(session);
            Files.createDirectory(session.resolve("workspace"));
            Files.createDirectory(session.resolve("state"));
            try (var input = ExampleWorkspace.class.getResourceAsStream("/demo/integration-guide.md")) {
                if (input == null) throw new IllegalStateException("DOCUMENT_FIXTURE_MISSING");
                Files.write(session.resolve("workspace").resolve(DOCUMENT), input.readAllBytes(), StandardOpenOption.CREATE_NEW);
            }
            Files.writeString(session.resolve("state").resolve("session.id"), sessionId, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);
            return new ExampleWorkspace(session);
        } catch (FileAlreadyExistsException exists) {
            throw new IllegalStateException("WORKSPACE_ALREADY_EXISTS", exists);
        } catch (IOException failure) {
            throw new IllegalStateException("WORKSPACE_INITIALIZATION_FAILED", failure);
        }
    }

    public static ExampleWorkspace open(Path root, String sessionId) {
        requireSessionId(sessionId);
        var result = new ExampleWorkspace(root.toAbsolutePath().normalize().resolve(sessionId));
        if (!Files.isDirectory(result.session, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(result.workspace, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(result.state, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(result.session) || Files.isSymbolicLink(result.workspace) || Files.isSymbolicLink(result.state)) {
            throw new IllegalStateException("WORKSPACE_NOT_FOUND");
        }
        return result;
    }

    public DocumentSnapshot read(String relativePath) {
        Path target = authorized(relativePath);
        try {
            if (Files.isSymbolicLink(target)) throw new IllegalArgumentException("DOCUMENT_SYMLINK_DENIED");
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("DOCUMENT_NOT_REGULAR");
            long size = Files.size(target);
            if (size > MAX_BYTES) throw new IllegalArgumentException("DOCUMENT_SIZE_LIMIT");
            byte[] bytes = Files.readAllBytes(target);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("DOCUMENT_SIZE_LIMIT");
            boolean bom = bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF;
            ByteBuffer body = ByteBuffer.wrap(bytes, bom ? 3 : 0, bytes.length - (bom ? 3 : 0));
            String content;
            try {
                content = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(body).toString();
            } catch (CharacterCodingException invalid) {
                throw new IllegalArgumentException("DOCUMENT_UTF8_REQUIRED", invalid);
            }
            return new DocumentSnapshot(DOCUMENT, content, sha256(bytes), bytes.length, bom, bytes);
        } catch (IOException failure) {
            throw new IllegalStateException("DOCUMENT_READ_FAILED", failure);
        }
    }

    public <T> T withExclusiveLock(Supplier<T> action) {
        Objects.requireNonNull(action);
        if (lockHeld.get()) return action.get();
        try {
            Files.createDirectories(state);
            if (Files.isSymbolicLink(state) || Files.isSymbolicLink(state.resolve("workspace.lock"))) {
                throw new IllegalStateException("WORKSPACE_LOCK_SYMLINK_DENIED");
            }
            try (var channel = FileChannel.open(state.resolve("workspace.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var ignored = tryWorkspaceLock(channel)) {
                lockHeld.set(true);
                try { return action.get(); }
                finally { lockHeld.remove(); }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("WORKSPACE_LOCK_FAILED", failure);
        }
    }

    public <T> T withExclusiveLockCallable(Callable<T> action) throws Exception {
        Objects.requireNonNull(action);
        if (lockHeld.get()) return action.call();
        try {
            Files.createDirectories(state);
            if (Files.isSymbolicLink(state) || Files.isSymbolicLink(state.resolve("workspace.lock"))) {
                throw new IllegalStateException("WORKSPACE_LOCK_SYMLINK_DENIED");
            }
            try (var channel = FileChannel.open(state.resolve("workspace.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var ignored = tryWorkspaceLock(channel)) {
                lockHeld.set(true);
                try { return action.call(); }
                finally { lockHeld.remove(); }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("WORKSPACE_LOCK_FAILED", failure);
        }
    }

    /** 调用方必须持有从 PREPARED 到 APPLIED 的稳定工作区锁。 */
    public void atomicReplace(String expectedHash, byte[] replacement) {
        atomicReplace(expectedHash, replacement, () -> { }, () -> { });
    }

    public void atomicReplace(String expectedHash, byte[] replacement, Runnable beforeTempWrite, Runnable afterRename) {
        if (replacement.length > MAX_BYTES) throw new IllegalArgumentException("DOCUMENT_SIZE_LIMIT");
        if (!lockHeld.get()) throw new IllegalStateException("WORKSPACE_LOCK_REQUIRED");
        try {
            var current = read(DOCUMENT);
            if (!current.contentHash().equals(expectedHash)) throw new IllegalArgumentException("DOCUMENT_HASH_CONFLICT");
            beforeTempWrite.run();
            Path temporary = Files.createTempFile(workspace, ".integration-guide-", ".tmp");
            try {
                try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                        ByteBuffer buffer = ByteBuffer.wrap(replacement);
                        while (buffer.hasRemaining()) output.write(buffer);
                    output.force(true);
                }
                Files.move(temporary, document, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                afterRename.run();
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (AtomicMoveNotSupportedException unsupported) {
            throw new IllegalStateException("ATOMIC_REPLACE_NOT_SUPPORTED", unsupported);
        } catch (IOException failure) {
            throw new IllegalStateException("DOCUMENT_WRITE_FAILED", failure);
        }
    }

    public byte[] encode(DocumentSnapshot snapshot, String content) {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        if (!snapshot.bom()) return body;
        byte[] bytes = new byte[body.length + 3];
        bytes[0] = (byte) 0xEF; bytes[1] = (byte) 0xBB; bytes[2] = (byte) 0xBF;
        System.arraycopy(body, 0, bytes, 3, body.length);
        return bytes;
    }

    public Path document() { return document; }
    public Path stateDirectory() { return state; }
    public Path sessionDirectory() { return session; }
    public boolean lockHeldByCurrentThread() { return lockHeld.get(); }

    private static java.nio.channels.FileLock tryWorkspaceLock(FileChannel channel) throws IOException {
        try {
            var lock = channel.tryLock();
            if (lock == null) throw new IllegalStateException("WORKSPACE_BUSY");
            return lock;
        } catch (OverlappingFileLockException busy) {
            throw new IllegalStateException("WORKSPACE_BUSY", busy);
        }
    }

    private Path authorized(String relativePath) {
        if (!DOCUMENT.equals(relativePath)) throw new IllegalArgumentException("DOCUMENT_PATH_DENIED");
        Path target = workspace.resolve(relativePath).normalize();
        if (!target.equals(document) || !target.startsWith(workspace)) throw new IllegalArgumentException("DOCUMENT_PATH_DENIED");
        return target;
    }

    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void requireSessionId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("INVALID_SESSION_ID");
        }
    }

    public record DocumentSnapshot(String path, String content, String contentHash, int byteLength,
                                   boolean bom, byte[] bytes) {
        public DocumentSnapshot { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
    }
}
