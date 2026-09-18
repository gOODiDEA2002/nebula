package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.support.ExampleWorkspace;

import java.util.LinkedHashMap;
import java.util.List;

/** 安全读取固定文档，并把匹配的 APPLIED 效果推进为 VERIFIED。 */
public final class ReadDocumentSource implements AgentToolSource {
    private final ExampleWorkspace workspace;
    private final ToolEffectStore effects;
    private final DocumentFaults faults;

    public ReadDocumentSource(ExampleWorkspace workspace, ToolEffectStore effects, DocumentFaults faults) {
        this.workspace = workspace; this.effects = effects; this.faults = faults;
    }

    @Override public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(DocumentMaintenanceToolCatalog.readDescriptor())); }

    @Override public AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) {
        return workspace.withExclusiveLock(() -> {
            faults.beforeReadVerification();
            var document = workspace.read(String.valueOf(invocation.arguments().get("path")));
            var owner = ToolEffectOwnerKey.from(context.identity());
            for (ToolEffectRecord effect : effects.findByRunId(owner, invocation.runId())) {
                if (effect.state() == ToolEffectState.APPLIED && effect.intendedAfterHash().equals(document.contentHash())) {
                    var verified = effect.transition(ToolEffectState.VERIFIED, document.contentHash(), context.now().toString(), null);
                    effects.compareAndSet(owner, effect, verified);
                }
            }
            var output = new LinkedHashMap<String, Object>();
            output.put("path", document.path()); output.put("content", document.content());
            output.put("contentHash", document.contentHash()); output.put("byteLength", document.byteLength());
            return ToolResultFactory.ok(invocation, DocumentMaintenanceToolCatalog.READ, "document_workspace",
                    "workspace_file", document.path(), output, context, true);
        });
    }
}
