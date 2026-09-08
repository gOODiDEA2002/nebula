package io.nebula.ai.spring.mcp;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.AgentToolSource;
import io.nebula.ai.agent.tool.SourceTrace;
import io.nebula.ai.agent.tool.SubjectCoverage;
import io.nebula.ai.agent.tool.ToolCatalogFragment;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.agent.tool.ToolCallPlan;
import io.nebula.ai.agent.tool.ToolCoverage;
import io.nebula.ai.agent.tool.ToolError;
import io.nebula.ai.agent.tool.ToolInvocation;
import io.nebula.ai.agent.tool.ToolPlanner;
import io.nebula.ai.agent.tool.ToolUsage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 把已冻结的 MCP 目录接入受控工具执行链（NB-07）。
 * <p>
 * 与受控 RAG 相同的边界：来源只负责在已获准的范围内取数并如实回执，
 * 权限、预算、取消、投影与模型可见性全部由 {@code ToolExecutor} 决定。
 * <ul>
 *   <li>发现：只暴露显式登记且在冻结目录中的工具；未连接时不暴露任何工具，
 *       远端运行期新增的工具不会进入本次运行的目录。</li>
 *   <li>调用：远端尝试通过工具许可计数，与本地工具共用同一份预算与取消语义。</li>
 *   <li>拒绝：未登记、未连接、已关闭一律在发起远端请求之前失败，且不计远端用量。</li>
 * </ul>
 */
public final class McpAgentToolSource implements AgentToolSource {

    private final String sourceId;
    private final SpringAIMcpClientService client;
    private final List<Binding> bindings;
    private final Map<String, Binding> byWire;
    private final Map<String, Binding> byTool;

    public McpAgentToolSource(String sourceId, SpringAIMcpClientService client, List<Binding> bindings) {
        McpToolRegistration.requireId(sourceId);
        this.sourceId = sourceId;
        this.client = Objects.requireNonNull(client);
        this.bindings = List.copyOf(Objects.requireNonNull(bindings));
        if (this.bindings.isEmpty()) throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
        Map<String, Binding> wires = new LinkedHashMap<>();
        Map<String, Binding> tools = new LinkedHashMap<>();
        for (Binding binding : this.bindings) {
            if (wires.putIfAbsent(binding.descriptor().wireName(), binding) != null
                    || tools.putIfAbsent(binding.toolId(), binding) != null) {
                throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
            }
        }
        this.byWire = Map.copyOf(wires);
        this.byTool = Map.copyOf(tools);
    }

    /**
     * 单个远端工具的接入声明。
     *
     * @param descriptor 目录描述符，{@code toolId} 必须与登记的远端工具一致
     * @param subjects   主体解析；计划与回执共用同一份实现，保证执行器主体核对成立
     * @param scope      范围判定；返回 false 时在派发前被拒，零远端调用
     * @param cost       本次调用的预算计划；远端调用至少需要一次远端额度
     */
    public record Binding(ToolCatalogSnapshot.Descriptor descriptor, McpSubjects subjects,
                          Predicate<Map<String, Object>> scope, ExecutionBudget.Cost cost) {

        public Binding {
            Objects.requireNonNull(descriptor, McpErrorCodes.INVALID_REGISTRATION);
            Objects.requireNonNull(subjects, McpErrorCodes.INVALID_REGISTRATION);
            Objects.requireNonNull(scope, McpErrorCodes.INVALID_REGISTRATION);
            Objects.requireNonNull(cost, McpErrorCodes.INVALID_REGISTRATION);
            if (cost.remote() < 1) throw new McpClientException(McpErrorCodes.INVALID_REGISTRATION);
        }

        public String toolId() {
            return descriptor.toolId();
        }
    }

    /** 目录发现只描述已冻结、已登记的能力；未连接时返回空目录而不是远端原始工具表。 */
    @Override
    public ToolCatalogFragment discover() {
        List<ToolCatalogSnapshot.Descriptor> exposed = new ArrayList<>();
        McpDirectorySnapshot frozen;
        try {
            frozen = client.directory();
        } catch (McpClientException notReady) {
            return new ToolCatalogFragment(List.of());
        }
        for (Binding binding : bindings) {
            if (frozen.exposes(binding.toolId())) exposed.add(binding.descriptor());
        }
        return new ToolCatalogFragment(List.copyOf(exposed));
    }

    /** 与描述符配套的计划器；主体解析与范围判定与来源共用同一份实现。 */
    public ToolPlanner planner(String toolId) {
        Binding binding = byTool.get(toolId);
        if (binding == null) throw new McpClientException(McpErrorCodes.TOOL_NOT_REGISTERED);
        return (run, arguments, context) ->
                new ToolCallPlan(binding.subjects().of(arguments), binding.cost(), binding.scope().test(arguments));
    }

    @Override
    public AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) {
        long started = System.nanoTime();
        Binding binding = byWire.get(invocation.wireName());
        if (binding == null) throw new McpClientException(McpErrorCodes.TOOL_NOT_REGISTERED);
        Map<String, Object> arguments = invocation.arguments();
        List<String> subjects = binding.subjects().of(arguments);
        context.requireActive();
        String revision;
        try {
            McpDirectorySnapshot frozen = client.directory();
            revision = frozen.revision();
            // 冻结目录之外的工具在发起远端请求之前拒绝，远端调用次数保持为零。
            if (!frozen.exposes(binding.toolId())) throw new McpClientException(McpErrorCodes.TOOL_NOT_REGISTERED);
        } catch (McpClientException rejected) {
            return failure(invocation, context, binding, subjects, null, false, rejected.code(), started);
        }
        // 远端尝试计入工具许可：额度耗尽时抛出，由执行器按预算语义收敛，与本地工具一致。
        context.toolPermit().remoteAttempt();
        Map<String, Object> view;
        try {
            view = client.call(binding.toolId(), arguments);
        } catch (McpClientException remoteFailure) {
            return failure(invocation, context, binding, subjects, revision, true, remoteFailure.code(), started);
        }
        return success(invocation, context, binding, subjects, revision, view, started);
    }

    private AgentToolResult success(ToolInvocation invocation, AgentExecutionContext context, Binding binding,
                                    List<String> subjects, String revision, Map<String, Object> view, long started) {
        boolean empty = view.isEmpty();
        List<SubjectCoverage> covered = subjects.stream()
                .map(subject -> new SubjectCoverage(subject, empty ? "EMPTY" : "FOUND", true, empty ? 0 : 1, "NONE", null))
                .toList();
        int returned = empty ? 0 : subjects.size();
        var coverage = new ToolCoverage(subjects.size(), returned, returned, true, "NONE", covered);
        var trace = new SourceTrace(UUID.randomUUID().toString(), sourceId, binding.descriptor().bindingId(), "PASSED",
                true, empty ? "EMPTY" : "OK", returned, elapsed(started), "KNOWN", revision, null, null);
        return new AgentToolResult("1.0", context.identity().runId(), invocation.invocationId(), binding.toolId(),
                empty ? "EMPTY" : "OK", view, List.of(), coverage, usage(context), List.of(trace), null);
    }

    /** 失败一律显式回执；远端失败不会退化成空成功，未派发时不产生远端用量。 */
    private AgentToolResult failure(ToolInvocation invocation, AgentExecutionContext context, Binding binding,
                                    List<String> subjects, String revision, boolean dispatched, String code, long started) {
        List<SubjectCoverage> covered = subjects.stream()
                .map(subject -> new SubjectCoverage(subject, "FAILED", false, 0, code, null))
                .toList();
        var coverage = new ToolCoverage(subjects.size(), 0, 0, false, code, covered);
        var trace = new SourceTrace(UUID.randomUUID().toString(), sourceId, binding.descriptor().bindingId(), "PASSED",
                dispatched, "FAILED", 0, elapsed(started), revision == null ? "UNKNOWN" : "KNOWN", revision, null, code);
        return new AgentToolResult("1.0", context.identity().runId(), invocation.invocationId(), binding.toolId(),
                "FAILED", Map.of(), List.of(), coverage, usage(context), List.of(trace), new ToolError(code, false));
    }

    private static ToolUsage usage(AgentExecutionContext context) {
        var usage = context.toolPermit().usage();
        return new ToolUsage(usage.remoteRequests(), usage.modelCalls(), usage.chargedTokens(), usage.estimatedAttempts());
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
