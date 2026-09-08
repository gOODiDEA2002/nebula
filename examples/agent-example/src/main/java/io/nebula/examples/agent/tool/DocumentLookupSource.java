package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.AgentToolSource;
import io.nebula.ai.agent.tool.SourceTrace;
import io.nebula.ai.agent.tool.SubjectCoverage;
import io.nebula.ai.agent.tool.ToolCatalogFragment;
import io.nebula.ai.agent.tool.ToolCoverage;
import io.nebula.ai.agent.tool.ToolInvocation;
import io.nebula.ai.agent.tool.ToolUsage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具来源：真正去取数据的一端，由应用实现。
 *
 * <p>来源要负三件事：<br>
 * 1. 通过 {@code context.toolPermit().remoteAttempt()} 在每次真实外部尝试前登记远端计量，
 *    框架据此判断预算是否耗尽；<br>
 * 2. 返回自洽的覆盖摘要（请求了几个主体、返回了几条、是否完整）与来源追踪（是否派发、范围校验、数据版本）；<br>
 * 3. 实耗只能取自 {@code toolPermit().usage()}，不得自行编造，也不得声明「复用了本次调用自身」。</p>
 *
 * <p>本示例读的是进程内的 {@link DocumentLibrary}，没有任何外部连接；换成真实数据源时，
 * 这个类的结构不需要改变。</p>
 */
public final class DocumentLookupSource implements AgentToolSource {
    private final DocumentLibrary library;
    private final AtomicInteger dispatches = new AtomicInteger();

    public DocumentLookupSource(DocumentLibrary library) { this.library = library; }

    /** 已派发次数：示例与测试用来证明「被范围拒绝的调用根本没有到达来源」。 */
    public int dispatches() { return dispatches.get(); }

    @Override
    public ToolCatalogFragment discover() {
        return new ToolCatalogFragment(List.of(DocumentLookup.descriptor()));
    }

    @Override
    public AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) {
        dispatches.incrementAndGet();
        context.toolPermit().remoteAttempt();
        String documentRef = String.valueOf(invocation.arguments().get("documentRef"));
        var used = context.toolPermit().usage();
        var usage = new ToolUsage(used.remoteRequests(), used.modelCalls(), used.chargedTokens(), used.estimatedAttempts());
        String traceId = "trace-" + invocation.invocationId();
        var document = library.find(documentRef);
        if (document.isEmpty()) {
            return new AgentToolResult("1.0", invocation.runId(), invocation.invocationId(), DocumentLookup.TOOL_ID, "EMPTY",
                    Map.of("documentRef", documentRef), List.of(),
                    new ToolCoverage(1, 0, 0, true, "NONE",
                            List.of(new SubjectCoverage(documentRef, "EMPTY", true, 0, "NONE", null))),
                    usage,
                    List.of(new SourceTrace(traceId, DocumentLookup.SOURCE_ID, DocumentLookup.BINDING_ID, "PASSED", true,
                            "EMPTY", 0, 0, "KNOWN", library.version(), null, null)),
                    null);
        }
        var found = document.get();
        // modelView 先带上完整正文，由投影器按白名单裁掉；这样「来源返回什么」与「模型看到什么」是两件事。
        Map<String, Object> modelView = new LinkedHashMap<>();
        modelView.put("documentRef", found.ref());
        modelView.put("title", found.title());
        modelView.put("excerpt", found.excerpt());
        modelView.put("fullText", found.fullText());
        var evidence = new Artifact("evidence-" + invocation.invocationId(), "EVIDENCE", "1.0",
                Map.of("documentRef", found.ref(), "title", found.title(), "fullText", found.fullText()),
                List.of(), "COMPLETE", context.now().toString());
        return new AgentToolResult("1.0", invocation.runId(), invocation.invocationId(), DocumentLookup.TOOL_ID, "OK",
                modelView, List.of(evidence),
                new ToolCoverage(1, 1, 1, true, "NONE",
                        List.of(new SubjectCoverage(documentRef, "FOUND", true, 1, "NONE", null))),
                usage,
                List.of(new SourceTrace(traceId, DocumentLookup.SOURCE_ID, DocumentLookup.BINDING_ID, "PASSED", true,
                        "OK", 1, 0, "KNOWN", library.version(), null, null)),
                null);
    }
}
