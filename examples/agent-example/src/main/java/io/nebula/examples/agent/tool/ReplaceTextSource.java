package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.support.ExampleWorkspace;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 只允许把 Atlas SDK 1.x 依赖行精确替换一次。 */
public final class ReplaceTextSource implements ControlledWriteToolSource {
    private final ExampleWorkspace workspace;
    private final ReleaseCatalog releases;
    private final DocumentFaults faults;

    public ReplaceTextSource(ExampleWorkspace workspace, ReleaseCatalog releases, DocumentFaults faults) {
        this.workspace = workspace; this.releases = releases; this.faults = faults;
    }

    @Override public <T> T withEffectLease(EffectAction<T> action) throws Exception {
        return workspace.withExclusiveLockCallable(action::run);
    }

    @Override public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(DocumentMaintenanceToolCatalog.replaceDescriptor())); }

    @Override public ToolEffectPreparation prepareEffect(ToolInvocation invocation, AgentExecutionContext context) {
        requireLease();
        Replacement replacement = replacement(invocation);
        return new ToolEffectPreparation(replacement.path(), replacement.beforeHash(), replacement.afterHash(), context.now().toString());
    }

    @Override public ToolExecutionOutcome invokePrepared(ToolInvocation invocation, ToolEffectRecord prepared,
                                                         ToolEffectOwnerKey owner, ToolEffectStore store,
                                                         AgentExecutionContext context) {
        requireLease();
        ToolEffectRecord current = store.findByOperationId(owner, prepared.operationId()).orElseThrow();
        if (!current.equals(prepared) || current.state() != ToolEffectState.PREPARED) {
            throw new IllegalStateException("EFFECT_NOT_OWNED_FOR_DISPATCH");
        }
        Replacement replacement = replacement(invocation);
        if (!replacement.beforeHash().equals(prepared.beforeHash()) || !replacement.afterHash().equals(prepared.intendedAfterHash())) {
            throw new IllegalArgumentException("EFFECT_PREPARATION_CHANGED");
        }
        workspace.atomicReplace(prepared.beforeHash(), replacement.bytes(), faults::beforeTempWrite,
                faults::afterRenameBeforeAppliedSave);
        ToolEffectRecord applied = store.compareAndSet(owner, prepared, prepared.transition(ToolEffectState.APPLIED,
                prepared.intendedAfterHash(), context.now().toString(), null));
        return new ToolExecutionOutcome(result(invocation, applied.operationId(), replacement, context, true), applied.reference());
    }

    @Override public ToolExecutionOutcome inspectEffect(ToolInvocation invocation, String operationId,
                                                        ToolEffectOwnerKey owner, ToolEffectStore store,
                                                        AgentExecutionContext context) {
        requireLease();
        ToolEffectRecord effect = store.findByOperationId(owner, operationId).orElseThrow();
        var document = workspace.read(effect.targetRef());
        if (!effect.intendedAfterHash().equals(document.contentHash())) throw new IllegalStateException("EFFECT_OBSERVATION_CONFLICT");
        Map<String, Object> args = invocation.arguments();
        String diff = "-" + args.get("oldText") + "\n+" + args.get("newText");
        return new ToolExecutionOutcome(result(invocation, operationId,
                new Replacement(effect.targetRef(), effect.beforeHash(), effect.intendedAfterHash(), new byte[0], diff),
                context, true), effect.reference());
    }

    private Replacement replacement(ToolInvocation invocation) {
        Map<String, Object> args = invocation.arguments();
        String path = String.valueOf(args.get("path"));
        String oldText = String.valueOf(args.get("oldText"));
        String newText = String.valueOf(args.get("newText"));
        String expectedHash = String.valueOf(args.get("expectedHash"));
        String releaseRef = String.valueOf(args.get("releaseRef"));
        if (!ReleaseCatalog.LATEST_STABLE_1_REF.equals(releaseRef)
                || releases.find(releaseRef).filter(r -> r.channel().equals("stable") && r.version().startsWith("1.")).isEmpty()) {
            throw new IllegalArgumentException("RELEASE_REFERENCE_DENIED");
        }
        if (!oldText.matches("当前依赖：Atlas SDK 1\\.[0-9]+\\.[0-9]+")
                || !"当前依赖：Atlas SDK 1.4.2".equals(newText)) {
            throw new IllegalArgumentException("DEPENDENCY_LINE_ONLY");
        }
        var before = workspace.read(path);
        if (!before.contentHash().equals(expectedHash)) throw new IllegalArgumentException("DOCUMENT_HASH_CONFLICT");
        int first = before.content().indexOf(oldText);
        if (first < 0 || first != before.content().lastIndexOf(oldText)) throw new IllegalArgumentException("DOCUMENT_MATCH_NOT_UNIQUE");
        String updated = before.content().substring(0, first) + newText + before.content().substring(first + oldText.length());
        byte[] bytes = workspace.encode(before, updated);
        return new Replacement(path, before.contentHash(), ExampleWorkspace.sha256(bytes), bytes,
                "-" + oldText + "\n+" + newText);
    }

    private AgentToolResult result(ToolInvocation call, String operationId, Replacement replacement,
                                   AgentExecutionContext context, boolean dispatched) {
        var data = new LinkedHashMap<String, Object>();
        data.put("operationId", operationId); data.put("beforeHash", replacement.beforeHash());
        data.put("afterHash", replacement.afterHash()); data.put("replacementCount", 1); data.put("diff", replacement.diff());
        return ToolResultFactory.ok(call, DocumentMaintenanceToolCatalog.REPLACE, "document_workspace_write",
                "workspace_file", replacement.path(), data, context, dispatched);
    }

    private void requireLease() {
        if (!workspace.lockHeldByCurrentThread()) throw new IllegalStateException("WORKSPACE_LOCK_REQUIRED");
    }

    private record Replacement(String path, String beforeHash, String afterHash, byte[] bytes, String diff) {
        private Replacement { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
    }
}
