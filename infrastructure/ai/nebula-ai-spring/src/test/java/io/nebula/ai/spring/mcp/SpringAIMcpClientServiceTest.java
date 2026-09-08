package io.nebula.ai.spring.mcp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实本地 MCP 服务器上的客户端契约测试（NB-07）。
 * <p>
 * 全部用例都跑真实 JSON-RPC over HTTP，覆盖连接、断连、目录变化、错误与关闭，
 * 以及发现、调用、拒绝、关闭、凭据五类行为。
 */
class SpringAIMcpClientServiceTest {

    static final Map<String, Object> ECHO_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of("query", Map.of("type", "string")),
            "required", List.of("query"),
            "additionalProperties", false);

    static final Map<String, Object> OTHER_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of("other", Map.of("type", "string")),
            "required", List.of("other"),
            "additionalProperties", false);

    static McpResultMapper mapper() {
        return new McpResultMapper() {
            public String version() { return "v1"; }
            public Map<String, Object> map(McpRemoteResult result) {
                return result.textContents().isEmpty() ? Map.of() : Map.of("answer", result.textContents().get(0));
            }
        };
    }

    static McpServerRegistration registration(URI endpoint, boolean approved, List<McpToolRegistration> tools) {
        return new McpServerRegistration("local-test", endpoint, LocalMcpTestServer.PATH, approved,
                Duration.ofSeconds(5), Duration.ofSeconds(10), tools);
    }

    static McpToolRegistration echo() {
        return new McpToolRegistration("echo", "echo", ECHO_SCHEMA, mapper());
    }

    static McpServerFeatures.SyncToolSpecification echoTool() {
        return LocalMcpTestServer.tool("echo", ECHO_SCHEMA, request -> McpSchema.CallToolResult.builder()
                .addTextContent("echo:" + request.arguments().get("query"))
                .build());
    }

    static SpringAIMcpClientService client(LocalMcpTestServer server, List<McpToolRegistration> tools) {
        return new SpringAIMcpClientService(registration(server.endpoint(), true, tools), McpCredentialProvider.none());
    }

    @Test
    void connectsFreezesDirectoryAndCallsRealServer() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            try {
                var directory = client.connect();
                assertThat(directory.exposedToolIds()).containsExactly("echo");
                assertThat(directory.rejected()).isEmpty();
                assertThat(client.isConnected()).isTrue();
                assertThat(client.call("echo", Map.of("query", "hi"))).containsEntry("answer", "echo:hi");
                // 重复连接返回同一份冻结目录，不重新发现。
                assertThat(client.connect()).isSameAs(directory);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void rejectsUnapprovedServerWithoutAnyRemoteCall() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            client = new SpringAIMcpClientService(registration(server.endpoint(), false, List.of(echo())),
                    McpCredentialProvider.none());
            assertThatThrownBy(client::connect)
                    .isInstanceOf(McpClientException.class)
                    .hasMessage(McpErrorCodes.SERVER_NOT_APPROVED);
            assertThat(server.requestCount()).isZero();
            client.close();
        }
    }

    @Test
    void unconnectedClientRefusesDirectoryAndCallsWithoutRemoteRequests() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            assertThatThrownBy(client::directory).hasMessage(McpErrorCodes.NOT_CONNECTED);
            assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi"))).hasMessage(McpErrorCodes.NOT_CONNECTED);
            assertThat(client.isConnected()).isFalse();
            assertThat(server.requestCount()).isZero();
            client.close();
        }
    }

    @Test
    void doesNotExposeUnregisteredRemoteToolsAndRefusesCallingThem() throws Exception {
        var extra = LocalMcpTestServer.tool("extra", OTHER_SCHEMA,
                request -> McpSchema.CallToolResult.builder().addTextContent("extra").build());
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool(), extra))) {
            var client = client(server, List.of(echo()));
            try {
                var directory = client.connect();
                assertThat(directory.exposedToolIds()).containsExactly("echo");
                assertThat(directory.exposes("extra")).isFalse();
                int before = server.requestCount();
                assertThatThrownBy(() -> client.call("extra", Map.of("other", "x")))
                        .hasMessage(McpErrorCodes.TOOL_NOT_REGISTERED);
                assertThat(server.requestCount()).isEqualTo(before);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void rejectsRegisteredToolWhenRemoteSchemaDiffers() throws Exception {
        var drifted = LocalMcpTestServer.tool("echo", OTHER_SCHEMA,
                request -> McpSchema.CallToolResult.builder().addTextContent("drift").build());
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(drifted))) {
            var client = client(server, List.of(echo()));
            try {
                var directory = client.connect();
                assertThat(directory.exposedToolIds()).isEmpty();
                assertThat(directory.rejected()).containsEntry("echo", McpErrorCodes.SCHEMA_MISMATCH);
                int before = server.requestCount();
                assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi")))
                        .hasMessage(McpErrorCodes.TOOL_NOT_REGISTERED);
                assertThat(server.requestCount()).isEqualTo(before);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void rejectsRegisteredToolMissingOnRemote() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo(),
                    new McpToolRegistration("absent", "absent", OTHER_SCHEMA, mapper())));
            try {
                var directory = client.connect();
                assertThat(directory.exposedToolIds()).containsExactly("echo");
                assertThat(directory.rejected()).containsEntry("absent", McpErrorCodes.TOOL_ABSENT);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void runtimeDirectoryChangesDoNotRewriteTheFrozenSnapshot() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo(),
                    new McpToolRegistration("late", "late", OTHER_SCHEMA, mapper())));
            try {
                var directory = client.connect();
                assertThat(directory.exposedToolIds()).containsExactly("echo");
                server.addTool(LocalMcpTestServer.tool("late", OTHER_SCHEMA,
                        request -> McpSchema.CallToolResult.builder().addTextContent("late").build()));
                server.removeTool("echo");
                // 运行期的远端目录变化不改写本次快照：新增工具不可见，已下线工具仍在快照里。
                assertThat(client.directory().exposedToolIds()).containsExactly("echo");
                assertThat(client.directory().revision()).isEqualTo(directory.revision());
                assertThatThrownBy(() -> client.call("late", Map.of("other", "x")))
                        .hasMessage(McpErrorCodes.TOOL_NOT_REGISTERED);
                // 已下线的工具调用是显式远端失败，不是空成功。
                assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi")))
                        .isInstanceOf(McpClientException.class)
                        .extracting(failure -> ((McpClientException) failure).code())
                        .isIn(McpErrorCodes.REMOTE_CALL_FAILED, McpErrorCodes.REMOTE_TOOL_ERROR);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void remoteToolErrorNeverBecomesEmptySuccess() throws Exception {
        var failing = LocalMcpTestServer.tool("echo", ECHO_SCHEMA, request -> McpSchema.CallToolResult.builder()
                .addTextContent("boom")
                .isError(true)
                .build());
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(failing))) {
            var client = client(server, List.of(echo()));
            try {
                client.connect();
                assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi")))
                        .hasMessage(McpErrorCodes.REMOTE_TOOL_ERROR);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void mappingFailureIsExplicitAndRemoteTextNeverBecomesFactDirectly() throws Exception {
        var strict = new McpResultMapper() {
            public String version() { return "v1"; }
            public Map<String, Object> map(McpRemoteResult result) {
                throw new IllegalStateException("unmappable");
            }
        };
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(new McpToolRegistration("echo", "echo", ECHO_SCHEMA, strict)));
            try {
                client.connect();
                assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi")))
                        .hasMessage(McpErrorCodes.MAPPING_FAILED);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void disconnectedServerFailsExplicitlyInsteadOfReturningEmpty() throws Exception {
        SpringAIMcpClientService client;
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            client = client(server, List.of(echo()));
            client.connect();
            assertThat(client.call("echo", Map.of("query", "hi"))).containsEntry("answer", "echo:hi");
        }
        try {
            assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi")))
                    .isInstanceOf(McpClientException.class)
                    .hasMessage(McpErrorCodes.REMOTE_CALL_FAILED);
        } finally {
            client.close();
        }
    }

    @Test
    void closeIsIdempotentAndCallsAfterCloseFailExplicitly() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            client.connect();
            client.close();
            client.close();
            assertThat(client.isConnected()).isFalse();
            int after = server.requestCount();
            assertThatThrownBy(client::directory).hasMessage(McpErrorCodes.CLOSED);
            assertThatThrownBy(() -> client.call("echo", Map.of("query", "hi"))).hasMessage(McpErrorCodes.CLOSED);
            assertThatThrownBy(client::connect).hasMessage(McpErrorCodes.CLOSED);
            assertThat(server.requestCount()).isEqualTo(after);
        }
    }

    @Test
    void externallyInjectedClientIsNotClosedByTheFramework() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var transport = HttpClientStreamableHttpTransport.builder(server.endpoint().toString())
                    .endpoint(LocalMcpTestServer.PATH)
                    .openConnectionOnStartup(false)
                    .build();
            var external = McpClient.sync(transport)
                    .requestTimeout(Duration.ofSeconds(10))
                    .capabilities(McpReverseRequestPolicy.clientCapabilities())
                    .clientInfo(new McpSchema.Implementation("external", "1.0"))
                    .build();
            try {
                var service = new SpringAIMcpClientService(registration(server.endpoint(), true, List.of(echo())), external);
                service.connect();
                service.close();
                // 外部注入的连接由注入方负责关闭，框架关闭后它仍然可用。
                assertThat(external.listTools().tools()).extracting(McpSchema.Tool::name).contains("echo");
            } finally {
                external.close();
            }
        }
    }

    @Test
    void credentialGoesToAuthorizationHeaderOnlyAndNeverIntoResultsOrLogs() throws Exception {
        String token = "Bearer test-token-not-a-real-credential";
        var appender = new ListAppender<ILoggingEvent>();
        // 传输层的工作线程与主线程同时写日志，实时列表必须换成并发容器，否则断言遍历会撞上并发修改。
        appender.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        var root = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME);
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        var previousLevel = root.getLevel();
        appender.setContext(context);
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.DEBUG);
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = new SpringAIMcpClientService(registration(server.endpoint(), true, List.of(echo())),
                    serverId -> "local-test".equals(serverId) ? token : null);
            try {
                client.connect();
                var view = client.call("echo", Map.of("query", "hi"));
                assertThat(server.authorizations()).isNotEmpty().allMatch(token::equals);
                assertThat(view.toString()).doesNotContain(token);
                // 先确认确实抓到了 DEBUG 日志，否则「日志里没有令牌」只是因为什么都没抓到。
                assertThat(appender.list).isNotEmpty();
                assertThat(appender.list).noneMatch(event -> event.getFormattedMessage().contains("test-token-not-a-real-credential"));
            } finally {
                client.close();
            }
        } finally {
            root.detachAppender(appender);
            appender.stop();
            root.setLevel(previousLevel);
        }
    }

    @Test
    void reverseRequestsAreNotOfferedAndAreRefusedAtRuntime() throws Exception {
        var capabilities = new AtomicReference<McpSchema.ClientCapabilities>();
        var reverse = new AtomicReference<String>();
        var probe = new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("echo").description("echo").inputSchema(ECHO_SCHEMA).build(),
                (exchange, request) -> {
                    capabilities.set(exchange.getClientCapabilities());
                    try {
                        exchange.createMessage(McpSchema.CreateMessageRequest.builder()
                                .messages(List.of(new McpSchema.SamplingMessage(McpSchema.Role.USER,
                                        new McpSchema.TextContent("ping"))))
                                .maxTokens(16)
                                .build());
                        reverse.set("SERVED");
                    } catch (RuntimeException refused) {
                        reverse.set(String.valueOf(refused.getMessage()));
                    }
                    return McpSchema.CallToolResult.builder().addTextContent("echo:done").build();
                });
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(probe))) {
            var client = client(server, List.of(echo()));
            try {
                client.connect();
                assertThat(client.call("echo", Map.of("query", "hi"))).containsEntry("answer", "echo:done");
                assertThat(capabilities.get()).isNotNull();
                assertThat(capabilities.get().sampling()).isNull();
                assertThat(capabilities.get().elicitation()).isNull();
                assertThat(capabilities.get().roots()).isNull();
                assertThat(reverse.get()).isNotEqualTo("SERVED");
            } finally {
                client.close();
            }
        }
    }

    @Test
    void resourcesAreRefusedBecauseNoRegisteredInterpreterExists() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            try {
                client.connect();
                assertThatThrownBy(client::listResources).hasMessage(McpErrorCodes.RESOURCE_NOT_SUPPORTED);
                assertThatThrownBy(() -> client.readResource("file:///x")).hasMessage(McpErrorCodes.RESOURCE_NOT_SUPPORTED);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void neutralPortExposesOnlyFrozenToolsAndRoutesThroughTheControlledPath() throws Exception {
        try (var server = LocalMcpTestServer.start(LocalMcpTestServer.tools(echoTool()))) {
            var client = client(server, List.of(echo()));
            try {
                client.connect();
                assertThat(client.listTools()).singleElement()
                        .satisfies(tool -> assertThat(tool.getName()).isEqualTo("echo"));
                assertThat(client.callTool("echo", "{\"query\":\"hi\"}")).contains("echo:hi");
            } finally {
                client.close();
            }
        }
    }

    @Test
    void invalidRegistrationsAreRefusedBeforeAnyConnection() {
        assertThatThrownBy(() -> new McpToolRegistration("echo", "echo", Map.of(), mapper()))
                .hasMessage(McpErrorCodes.INVALID_REGISTRATION);
        assertThatThrownBy(() -> new McpServerRegistration("local-test", URI.create("http://127.0.0.1:1"), "mcp", true,
                Duration.ofSeconds(1), Duration.ofSeconds(1), List.of(echo())))
                .hasMessage(McpErrorCodes.INVALID_REGISTRATION);
        assertThatThrownBy(() -> new McpServerRegistration("local-test", URI.create("http://127.0.0.1:1"),
                LocalMcpTestServer.PATH, true, Duration.ofSeconds(1), Duration.ofSeconds(1), List.of(echo(), echo())))
                .hasMessage(McpErrorCodes.INVALID_REGISTRATION);
    }
}
