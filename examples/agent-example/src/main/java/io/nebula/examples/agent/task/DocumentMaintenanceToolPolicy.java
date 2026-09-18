package io.nebula.examples.agent.task;

import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.support.ExampleWorkspace;
import io.nebula.examples.agent.tool.DocumentMaintenanceToolCatalog;
import io.nebula.examples.agent.tool.ReleaseCatalog;

import java.util.Map;
import java.util.Objects;

/** 将模型给出的写参数逐项绑定到已接受的版本与读取证据。 */
public final class DocumentMaintenanceToolPolicy implements AgentToolPolicy {
    @Override public ToolDecision authorize(AgentRunView run, ResolvedTool tool, ToolInvocation invocation) {
        try {
            Map<String, Object> args = invocation.arguments(); Map<String, Object> state = run.state();
            if (DocumentMaintenanceToolCatalog.SEARCH.equals(tool.descriptor().toolId())) {
                boolean allowed = Objects.equals(args.get("product"), run.input().get("product"))
                        && args.get("major") instanceof Number major && major.intValue() == 1
                        && "stable".equals(args.get("channel"));
                return allowed ? ToolDecision.allow() : ToolDecision.deny("SEARCH_EVIDENCE_SCOPE_MISMATCH");
            }
            if (DocumentMaintenanceToolCatalog.READ.equals(tool.descriptor().toolId())) {
                return ExampleWorkspace.DOCUMENT.equals(args.get("path"))
                        ? ToolDecision.allow() : ToolDecision.deny("DOCUMENT_PATH_MISMATCH");
            }
            if (!DocumentMaintenanceToolCatalog.REPLACE.equals(tool.descriptor().toolId())) {
                return ToolDecision.deny("TOOL_NOT_BOUND");
            }
            boolean allowed = "apply".equals(run.input().get("mode"))
                    && Boolean.TRUE.equals(run.input().get("explicitModification"))
                    && "Atlas SDK".equals(run.input().get("product"))
                    && Boolean.TRUE.equals(state.get("searchSeen")) && Boolean.TRUE.equals(state.get("readSeen"))
                    && Boolean.TRUE.equals(state.get("releaseFound"))
                    && ReleaseCatalog.LATEST_STABLE_1_REF.equals(state.get("releaseRef"))
                    && "1.4.2".equals(state.get("targetVersion"))
                    && Objects.equals(args.get("releaseRef"), state.get("releaseRef"))
                    && Objects.equals(args.get("expectedHash"), state.get("documentHash"))
                    && ExampleWorkspace.DOCUMENT.equals(args.get("path"))
                    && "当前依赖：Atlas SDK 1.4.2".equals(args.get("newText"))
                    && exactDependencyLine(String.valueOf(state.get("documentContent"))).equals(args.get("oldText"));
            return allowed ? ToolDecision.allow() : ToolDecision.deny("WRITE_EVIDENCE_MISMATCH");
        } catch (RuntimeException invalid) {
            return ToolDecision.deny("WRITE_EVIDENCE_MISMATCH");
        }
    }

    private static String exactDependencyLine(String content) {
        return content.lines().filter(line -> line.matches("当前依赖：Atlas SDK 1\\.[0-9]+\\.[0-9]+"))
                .reduce((first, second) -> { throw new IllegalArgumentException("DEPENDENCY_LINE_NOT_UNIQUE"); })
                .orElseThrow(() -> new IllegalArgumentException("DEPENDENCY_LINE_MISSING"));
    }
}
