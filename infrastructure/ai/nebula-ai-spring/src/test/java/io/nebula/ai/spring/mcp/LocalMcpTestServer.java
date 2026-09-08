package io.nebula.ai.spring.mcp;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityValidator;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.startup.Tomcat;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 本地真实 MCP 服务器（测试用，NB-07）。
 * <p>
 * 在嵌入式 Tomcat 上跑 MCP Java SDK 的 Streamable HTTP 服务端，客户端走真实 JSON-RPC over HTTP，
 * 不是内存桩。地址一律为回环随机端口，不含任何真实服务器地址或凭据。
 */
final class LocalMcpTestServer implements AutoCloseable {

    static final String PATH = "/mcp";

    /** 监听端口段：避开内核临时端口段（macOS 49152 起、Linux 32768 起），见 startOnStablePort。 */
    private static final int PORT_MIN = 20000;
    private static final int PORT_MAX = 29999;
    private static final int PORT_ATTEMPTS = 20;
    private static final java.util.Random RANDOM = new java.util.Random();

    private final Tomcat tomcat;
    private final McpSyncServer server;
    private final AtomicInteger requests;
    private final List<String> authorizations;
    private final URI endpoint;

    private LocalMcpTestServer(Tomcat tomcat, McpSyncServer server, AtomicInteger requests,
                               List<String> authorizations, URI endpoint) {
        this.tomcat = tomcat;
        this.server = server;
        this.requests = requests;
        this.authorizations = authorizations;
        this.endpoint = endpoint;
    }

    static LocalMcpTestServer start(List<McpServerFeatures.SyncToolSpecification> tools) throws Exception {
        var provider = HttpServletStreamableServerTransportProvider.builder()
                .mcpEndpoint(PATH)
                // JDK HttpClient 不发 Origin 头，测试内跳过来源校验；生产由应用侧网关负责。
                .securityValidator(ServerTransportSecurityValidator.NOOP)
                .build();
        var server = McpServer.sync(provider)
                .serverInfo("nebula-local-test", "1.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .requestTimeout(Duration.ofSeconds(10))
                .immediateExecution(true)
                .tools(tools)
                .build();
        var requests = new AtomicInteger();
        var authorizations = new CopyOnWriteArrayList<String>();
        var servlet = new RecordingServlet(provider, requests, authorizations);
        var tomcat = startOnStablePort(servlet);
        int port = tomcat.getConnector().getLocalPort();
        return new LocalMcpTestServer(tomcat, server, requests, authorizations, URI.create("http://127.0.0.1:" + port));
    }

    /**
     * 在系统临时端口段之外监听。
     * <p>
     * 端口 0 会从内核临时端口段取号，同一段也是本机 HTTP 客户端连接的来源端口段：整仓构建里前置模块留下大量
     * TIME_WAIT 连接，新监听端口撞上其中一个四元组时，握手会被内核 RST，表现为
     * {@code HTTP/1.1 header parser received no bytes}（曾在一次全量 verify 中命中一次）。
     * 固定取临时端口段以外的号段，撞号即换下一个，避免这类与被测逻辑无关的偶发失败。
     */
    private static Tomcat startOnStablePort(HttpServlet servlet) throws Exception {
        Exception lastFailure = null;
        for (int attempt = 0; attempt < PORT_ATTEMPTS; attempt++) {
            int port = PORT_MIN + RANDOM.nextInt(PORT_MAX - PORT_MIN + 1);
            var tomcat = new Tomcat();
            String base = Files.createTempDirectory("nebula-mcp-test").toString();
            tomcat.setBaseDir(base);
            tomcat.setPort(port);
            var context = tomcat.addContext("", base);
            Tomcat.addServlet(context, "mcp", servlet).setAsyncSupported(true);
            context.addServletMappingDecoded(PATH, "mcp");
            context.addServletMappingDecoded(PATH + "/*", "mcp");
            tomcat.getConnector();
            try {
                tomcat.start();
                return tomcat;
            } catch (Exception occupied) {
                lastFailure = occupied;
                try {
                    tomcat.destroy();
                } catch (Exception ignored) {
                    // 端口占用时的清理失败不掩盖真正的启动失败
                }
            }
        }
        throw new IllegalStateException("测试服务器无可用端口", lastFailure);
    }

    URI endpoint() {
        return endpoint;
    }

    int requestCount() {
        return requests.get();
    }

    List<String> authorizations() {
        return List.copyOf(authorizations);
    }

    void addTool(McpServerFeatures.SyncToolSpecification tool) {
        server.addTool(tool);
    }

    void removeTool(String name) {
        server.removeTool(name);
    }

    @Override
    public void close() {
        try {
            server.closeGracefully();
        } catch (RuntimeException ignored) {
            // 测试收尾，忽略关闭异常
        }
        try {
            tomcat.stop();
            tomcat.destroy();
        } catch (Exception ignored) {
            // 测试收尾，忽略关闭异常
        }
    }

    static McpServerFeatures.SyncToolSpecification tool(String name, Map<String, Object> schema,
                                                       Function<McpSchema.CallToolRequest, McpSchema.CallToolResult> handler) {
        var descriptor = McpSchema.Tool.builder().name(name).description(name).inputSchema(schema).build();
        return new McpServerFeatures.SyncToolSpecification(descriptor, (exchange, request) -> handler.apply(request));
    }

    static List<McpServerFeatures.SyncToolSpecification> tools(McpServerFeatures.SyncToolSpecification... specs) {
        return new ArrayList<>(List.of(specs));
    }

    /** 记录请求数与授权头；请求体不落任何日志。 */
    private static final class RecordingServlet extends HttpServlet {

        private final HttpServlet delegate;
        private final AtomicInteger requests;
        private final List<String> authorizations;

        private RecordingServlet(HttpServlet delegate, AtomicInteger requests, List<String> authorizations) {
            this.delegate = delegate;
            this.requests = requests;
            this.authorizations = authorizations;
        }

        @Override
        public void service(ServletRequest request, ServletResponse response) throws ServletException, IOException {
            requests.incrementAndGet();
            if (request instanceof HttpServletRequest http) {
                String authorization = http.getHeader("Authorization");
                if (authorization != null) authorizations.add(authorization);
            }
            delegate.service(request, response);
        }
    }
}
