package io.nebula.ai.spring.mcp;

import io.modelcontextprotocol.spec.McpSchema;
import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.CancellationSignal;
import io.nebula.ai.agent.model.TaskPolicyVersion;
import io.nebula.ai.agent.tool.AgentToolPolicy;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.ToolBinding;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.agent.tool.ToolDecision;
import io.nebula.ai.agent.tool.ToolExecutor;
import io.nebula.ai.agent.tool.ToolInvocation;
import io.nebula.ai.agent.tool.ToolProjection;
import io.nebula.ai.agent.tool.ToolResultLimits;
import io.nebula.ai.agent.tool.ToolResultProjector;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static io.nebula.ai.spring.mcp.SpringAIMcpClientServiceTest.ECHO_SCHEMA;
import static io.nebula.ai.spring.mcp.SpringAIMcpClientServiceTest.echo;
import static io.nebula.ai.spring.mcp.SpringAIMcpClientServiceTest.echoTool;
import static io.nebula.ai.spring.mcp.SpringAIMcpClientServiceTest.mapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MCP 来源接入受控执行链的契约测试（NB-07）。
 * <p>
 * 远端服务器是真实的本地 MCP 服务器；权限、预算、取消与投影全部由 {@code ToolExecutor} 决定，
 * 用例断言的是「与本地工具同一套语义」，不是来源自报的结果。
 */
class McpAgentToolSourceTest {

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of("answer", Map.of("type", "string")),
            "required", List.of("answer"),
            "additionalProperties", false);

    private static final ToolCatalogSnapshot.Descriptor DESCRIPTOR = new ToolCatalogSnapshot.Descriptor(
            "echo", "mcp-echo", "mcp_echo", "v1", true, Set.of("read"),
            ToolCatalogSnapshot.DataClass.PUBLIC, "v1", ECHO_SCHEMA, OUTPUT_SCHEMA, Map.of());

    private static final ToolCatalogSnapshot.Identity IDENTITY = new ToolCatalogSnapshot.Identity(
            "run", "app", "service", "user", "scope-v1", Set.of("read"), Set.of(ToolCatalogSnapshot.DataClass.PUBLIC));

    private static final class Fixture implements AutoCloseable {
        // 预算截止时间用账本自己的单调时钟表达，测试内固定为 0，避免真实耗时把用例判成超时。
        private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
        private final ExecutionBudget budget;
        private final AgentExecutionContext context;
        private final SourceExecutionPool pool = new SourceExecutionPool(2, 2);
        private final ToolCatalogSnapshot catalog = new ToolCatalogSnapshot(IDENTITY, "v1", List.of(DESCRIPTOR));
        private final AgentRunView run;
        private final McpAgentToolSource source;

        private Fixture(SpringAIMcpClientService client, Predicate<Map<String, Object>> scope, int remoteLimit) {
            budget = new ExecutionBudget(new ExecutionBudget.Limits(8, 64, remoteLimit, 10000, 1000),
                    new ExecutionBudget.Deadlines(60000, 90000, 120000, 1), clock::get);
            context = new AgentExecutionContext(IDENTITY, budget, new CancellationSignal(), Clock.systemUTC(), "trace");
            source = new McpAgentToolSource("mcp-local", client,
                    List.of(new McpAgentToolSource.Binding(DESCRIPTOR, arguments -> List.of("subject"), scope,
                            new ExecutionBudget.Cost(1, 0, 0))));
            var request = new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", Map.of(),
                    AgentRunRequest.hash("task", "v1", Map.of(), null), null);
            run = new AgentRunView(new AgentRunSnapshot("1.0", "run", 0, "RUNNING", request,
                    new TaskPolicyVersion("task", "v1", "v1", "v1", "v1", "v1"), List.of(DESCRIPTOR),
                    new AgentBudgetSnapshot(budget.limits(), budget.deadlines(), budget.snapshot(), 0, 2), "VERIFY",
                    Map.of(), List.of(), List.of(), "2026-09-08T00:03:00Z", "2026-09-08T00:02:00Z", 0, null));
        }

        private AgentToolResult execute(String invocationId, String arguments) {
            var binding = new ToolBinding(DESCRIPTOR, source, source.planner("echo"), projector(),
                    new ToolResultLimits(262144, 16384), Duration.ofSeconds(10));
            AgentToolPolicy policy = (run, tool, call) -> ToolDecision.allow();
            return new ToolExecutor(catalog, List.of(binding), policy, pool)
                    .execute(run, new ToolInvocation("run", invocationId, "mcp_echo", "v1", arguments), Set.of("echo"), context);
        }

        public void close() {
            context.close();
            pool.close();
        }
    }

    private static ToolResultProjector projector() {
        return new ToolResultProjector() {
            public String version() { return "v1"; }
            public ToolProjection project(AgentToolResult result, AgentExecutionContext context) {
                return new ToolProjection(result.modelView(), result.artifacts(), result.coverage());
            }
        };
    }

    private static SpringAIMcpClientService client(LocalMcpTestServer server, List<McpToolRegistration> tools) {
        return new SpringAIMcpClientService(new McpServerRegistration("local-test", server.endpoint(),
                LocalMcpTestServer.PATH, true, Duration.ofSeconds(5), Duration.ofSeconds(10), tools),
                McpCredentialProvider.none());
    }

    @Test
    void remoteToolRunsThroughTheSameExecutorBudgetAndProjection() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            client.connect();
            try (var fixture = new Fixture(client, arguments -> true, 4)) {
                var result = fixture.execute("call-1", "{\"query\":\"hi\"}");
                assertThat(result.status()).isEqualTo("OK");
                assertThat(result.modelView()).containsExactlyEntriesOf(Map.of("answer", "echo:hi"));
                assertThat(result.usage().remoteRequests()).isEqualTo(1);
                assertThat(fixture.budget.snapshot().remote()).isEqualTo(1);
                assertThat(fixture.budget.snapshot().reservedRemote()).isZero();
                assertThat(result.sourceTrace()).singleElement().satisfies(trace -> {
                    assertThat(trace.bindingId()).isEqualTo("mcp-echo");
                    assertThat(trace.dispatched()).isTrue();
                    assertThat(trace.sourceVersion()).isEqualTo(client.directory().revision());
                });
            } finally {
                client.close();
            }
        }
    }

    @Test
    void outOfScopeCallIsRejectedBeforeAnyRemoteRequest() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            client.connect();
            int connected = server.requestCount();
            try (var fixture = new Fixture(client, arguments -> false, 4)) {
                var result = fixture.execute("call-1", "{\"query\":\"hi\"}");
                assertThat(result.status()).isEqualTo("SCOPE_REJECTED");
                assertThat(result.sourceTrace()).allMatch(trace -> !trace.dispatched());
                assertThat(result.usage().remoteRequests()).isZero();
                assertThat(server.requestCount()).isEqualTo(connected);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void closedClientFailsExplicitlyWithoutRemoteUsage() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            client.connect();
            client.close();
            int closed = server.requestCount();
            try (var fixture = new Fixture(client, arguments -> true, 4)) {
                var result = fixture.execute("call-1", "{\"query\":\"hi\"}");
                assertThat(result.status()).isEqualTo("FAILED");
                assertThat(result.error().code()).isEqualTo("SOURCE_REPORTED_FAILURE");
                assertThat(result.usage().remoteRequests()).isZero();
                assertThat(result.modelView()).isEmpty();
                assertThat(server.requestCount()).isEqualTo(closed);
            }
        }
    }

    @Test
    void toolRejectedByTheFrozenDirectoryCannotBeCalled() throws Exception {
        var drifted = LocalMcpTestServer.tool("echo", Map.of("type", "object", "properties", Map.of(),
                "additionalProperties", false), request -> McpSchema.CallToolResult.builder().addTextContent("drift").build());
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(drifted))) {
            var client = client(server, List.of(echo()));
            var directory = client.connect();
            assertThat(directory.rejected()).containsEntry("echo", McpErrorCodes.SCHEMA_MISMATCH);
            int connected = server.requestCount();
            try (var fixture = new Fixture(client, arguments -> true, 4)) {
                assertThat(fixture.source.discover().tools()).isEmpty();
                var result = fixture.execute("call-1", "{\"query\":\"hi\"}");
                assertThat(result.status()).isEqualTo("FAILED");
                assertThat(result.usage().remoteRequests()).isZero();
                assertThat(server.requestCount()).isEqualTo(connected);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void remoteFailureIsNeverReportedAsEmptySuccess() throws Exception {
        var failing = LocalMcpTestServer.tool("echo", ECHO_SCHEMA, request -> McpSchema.CallToolResult.builder()
                .addTextContent("boom").isError(true).build());
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(failing))) {
            var client = client(server, List.of(echo()));
            client.connect();
            try (var fixture = new Fixture(client, arguments -> true, 4)) {
                var result = fixture.execute("call-1", "{\"query\":\"hi\"}");
                assertThat(result.status()).isEqualTo("FAILED");
                assertThat(result.error().code()).isEqualTo("SOURCE_REPORTED_FAILURE");
                assertThat(result.coverage().complete()).isFalse();
                assertThat(result.coverage().returned()).isZero();
                assertThat(result.usage().remoteRequests()).isEqualTo(1);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void exhaustedRemoteBudgetStopsTheCallBeforeTheRemoteRequest() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            client.connect();
            int connected = server.requestCount();
            try (var fixture = new Fixture(client, arguments -> true, 0)) {
                var result = fixture.execute("call-1", "{\"query\":\"hi\"}");
                assertThat(result.status()).isEqualTo("FAILED");
                assertThat(result.error().code()).isEqualTo("REMOTE_LIMIT");
                assertThat(server.requestCount()).isEqualTo(connected);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void discoveryOnlyExposesFrozenRegisteredToolsAndIgnoresRuntimeAdditions() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            try (var fixture = new Fixture(client, arguments -> true, 4)) {
                // 未连接：目录不可用时不暴露任何工具，避免把远端能力当成已获准工具。
                assertThat(fixture.source.discover().tools()).isEmpty();
                client.connect();
                assertThat(fixture.source.discover().tools()).containsExactly(DESCRIPTOR);
                server.addTool(LocalMcpTestServer.tool("late", Map.of("type", "object", "properties", Map.of(),
                        "additionalProperties", false), request -> McpSchema.CallToolResult.builder().addTextContent("late").build()));
                assertThat(fixture.source.discover().tools()).containsExactly(DESCRIPTOR);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void unregisteredBindingIsRefusedWhenBuildingThePlanner() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            try (var fixture = new Fixture(client, arguments -> true, 4)) {
                assertThatThrownBy(() -> fixture.source.planner("missing"))
                        .hasMessage(McpErrorCodes.TOOL_NOT_REGISTERED);
                assertThatThrownBy(() -> new McpAgentToolSource("mcp-local", client, List.of()))
                        .hasMessage(McpErrorCodes.INVALID_REGISTRATION);
                assertThatThrownBy(() -> new McpAgentToolSource("mcp-local", client, List.of(
                        new McpAgentToolSource.Binding(DESCRIPTOR, arguments -> List.of("subject"), arguments -> true,
                                new ExecutionBudget.Cost(0, 0, 0)))))
                        .hasMessage(McpErrorCodes.INVALID_REGISTRATION);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void mapperVersionIsPinnedByTheRegistration() {
        var registration = new McpToolRegistration("echo", "echo", ECHO_SCHEMA, mapper());
        assertThat(registration.mappingVersion()).isEqualTo("v1");
    }
}
