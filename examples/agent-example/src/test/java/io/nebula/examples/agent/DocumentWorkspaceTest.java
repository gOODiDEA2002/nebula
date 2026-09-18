package io.nebula.examples.agent;

import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.support.ExampleWorkspace;
import io.nebula.examples.agent.support.LocalToolEffectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentWorkspaceTest {
    @TempDir Path temp;

    @Test
    void initializationIsNonDestructiveAndReadingRejectsSymlinkTraversalAndOversize() throws Exception {
        var workspace = ExampleWorkspace.initialize(temp, "session");
        var snapshot = workspace.read("integration-guide.md");
        assertThat(snapshot.content()).contains("Atlas SDK 1.4.0");
        assertThat(snapshot.byteLength()).isEqualTo(Files.size(workspace.document()));
        assertThatThrownBy(() -> ExampleWorkspace.initialize(temp, "session")).hasMessage("WORKSPACE_ALREADY_EXISTS");
        assertThatThrownBy(() -> workspace.read("../outside.md")).hasMessage("DOCUMENT_PATH_DENIED");

        Files.delete(workspace.document());
        Files.createSymbolicLink(workspace.document(), temp.resolve("outside.md"));
        assertThatThrownBy(() -> workspace.read("integration-guide.md")).hasMessage("DOCUMENT_SYMLINK_DENIED");
    }

    @Test
    void effectStorePersistsIdempotencyCasAndOwnerIsolationAcrossRestart() {
        var firstIdentity = new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                Set.of("write"), Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var otherIdentity = new ToolCatalogSnapshot.Identity("run", "app", "service", "other", "scope",
                Set.of("write"), Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var owner = ToolEffectOwnerKey.from(firstIdentity);
        var other = ToolEffectOwnerKey.from(otherIdentity);
        var intent = new ToolEffectIntent("2.0", owner.digest(), "operation", "run", "replace",
                "integration-guide.md", "a".repeat(64), "b".repeat(64), "c".repeat(64), "2026-09-18T00:00:00Z");
        var store = new LocalToolEffectStore(temp.resolve("effects"));

        var prepared = store.prepare(owner, intent);
        var reused = store.prepare(owner, intent);
        assertThat(prepared.created()).isTrue();
        assertThat(reused.created()).isFalse();
        assertThat(store.findByOperationId(other, "operation")).isEmpty();

        var applied = prepared.record().transition(ToolEffectState.APPLIED, "c".repeat(64),
                "2026-09-18T00:00:01Z", null);
        store.compareAndSet(owner, prepared.record(), applied);
        var restarted = new LocalToolEffectStore(temp.resolve("effects"));
        assertThat(restarted.findByRunId(owner, "run")).singleElement().isEqualTo(applied);
        var illegalRollback = new ToolEffectRecord("2.0", applied.ownerDigest(), applied.operationId(), applied.runId(),
                applied.toolId(), applied.targetRef(), applied.inputDigest(), applied.beforeHash(), applied.intendedAfterHash(),
                null, ToolEffectState.PREPARED, applied.revision() + 1, "2026-09-18T00:00:02Z", null);
        assertThatThrownBy(() -> restarted.compareAndSet(owner, applied, illegalRollback))
                .hasMessage("INVALID_EFFECT_TRANSITION");
        assertThatThrownBy(() -> restarted.compareAndSet(other, applied,
                applied.transition(ToolEffectState.VERIFIED, "c".repeat(64), "2026-09-18T00:00:02Z", null)))
                .hasMessage("EFFECT_OWNER_MISMATCH");
        var changedHashes = new ToolEffectIntent("2.0", owner.digest(), "operation", "run", "replace",
                "integration-guide.md", "a".repeat(64), "d".repeat(64), "e".repeat(64), "2026-09-18T00:00:03Z");
        assertThatThrownBy(() -> restarted.prepare(owner, changedHashes)).hasMessage("EFFECT_DIGEST_CONFLICT");
    }

    @Test
    void readingEnforcesTheExactByteBoundaryUtf8AndPreservesBomAndCrLfOnReplace() throws Exception {
        var workspace = ExampleWorkspace.initialize(temp, "bytes");
        Files.write(workspace.document(), "a".repeat(ExampleWorkspace.MAX_BYTES).getBytes(StandardCharsets.UTF_8));
        assertThat(workspace.read(ExampleWorkspace.DOCUMENT).byteLength()).isEqualTo(ExampleWorkspace.MAX_BYTES);
        Files.write(workspace.document(), "a".repeat(ExampleWorkspace.MAX_BYTES + 1).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> workspace.read(ExampleWorkspace.DOCUMENT)).hasMessage("DOCUMENT_SIZE_LIMIT");
        Files.write(workspace.document(), new byte[]{(byte) 0xC3, 0x28});
        assertThatThrownBy(() -> workspace.read(ExampleWorkspace.DOCUMENT)).hasMessage("DOCUMENT_UTF8_REQUIRED");

        byte[] original = ("\uFEFF标题\r\n当前依赖：Atlas SDK 1.4.0\r\n结尾\r\n").getBytes(StandardCharsets.UTF_8);
        Files.write(workspace.document(), original);
        var before = workspace.read(ExampleWorkspace.DOCUMENT);
        String updated = before.content().replace("Atlas SDK 1.4.0", "Atlas SDK 1.4.2");
        workspace.withExclusiveLock(() -> { workspace.atomicReplace(before.contentHash(), workspace.encode(before, updated)); return null; });
        byte[] after = Files.readAllBytes(workspace.document());
        assertThat(after).startsWith((byte) 0xEF, (byte) 0xBB, (byte) 0xBF);
        assertThat(new String(after, StandardCharsets.UTF_8)).contains("\r\n当前依赖：Atlas SDK 1.4.2\r\n");
    }
}
