package io.nebula.ai.spring.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.nebula.ai.core.mcp.McpClientService;
import io.nebula.ai.core.mcp.McpResource;
import io.nebula.ai.core.mcp.McpTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 基于 MCP Java SDK 同步客户端的真实实现（NB-07）。
 * <p>
 * 行为边界：
 * <ul>
 *   <li>发现：只连接显式登记且已获准的服务器；目录在连接时一次冻结，远端后续目录变化不改写本次快照；
 *       远端多出来的工具不会被暴露，登记但 schema 不一致的工具同样不暴露。</li>
 *   <li>调用：只允许调用冻结目录中的工具；纯文本结果交由已登记的映射器解释，不直接成为事实。</li>
 *   <li>拒绝：未获准服务器、未登记工具、已关闭客户端一律显式抛出且零远端调用；远端失败不转成空成功。</li>
 *   <li>关闭：只释放框架自建的客户端；外部注入的客户端由注入方负责关闭。关闭后的调用明确失败。</li>
 *   <li>凭据：令牌由 {@link McpCredentialProvider} 解析，只写入 HTTP 授权头，不进入参数、结果与日志。</li>
 * </ul>
 * 反向请求（sampling/elicitation/roots）按 {@link McpReverseRequestPolicy} 固定策略处理：
 * 初始化时不声明任何反向能力，也不注册任何反向回调。
 */
public class SpringAIMcpClientService implements McpClientService {

    private static final Logger logger = LoggerFactory.getLogger(SpringAIMcpClientService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CLIENT_NAME = "nebula-ai-mcp-client";
    private static final String CLIENT_VERSION = "1.0";

    private final McpServerRegistration registration;
    private final Supplier<McpSyncClient> factory;
    private final boolean ownsClient;
    private final Object lifecycle = new Object();

    private volatile McpSyncClient client;
    private volatile McpDirectorySnapshot directory;
    private volatile boolean closed;

    /** 框架自建客户端：连接由框架建立，关闭时由框架释放。 */
    public SpringAIMcpClientService(McpServerRegistration registration, McpCredentialProvider credentials) {
        this.registration = Objects.requireNonNull(registration);
        Objects.requireNonNull(credentials);
        this.factory = () -> build(registration, credentials);
        this.ownsClient = true;
    }

    /** 外部注入客户端：框架不创建也不关闭该连接，只做登记校验与目录冻结。 */
    public SpringAIMcpClientService(McpServerRegistration registration, McpSyncClient externalClient) {
        this.registration = Objects.requireNonNull(registration);
        this.client = Objects.requireNonNull(externalClient);
        this.factory = () -> externalClient;
        this.ownsClient = false;
    }

    /**
     * 显式连接并冻结目录；重复调用返回同一份快照。
     * 连接配置不等于任务受理，因此构造函数不建连，由应用在获准后显式发起。
     */
    public McpDirectorySnapshot connect() {
        synchronized (lifecycle) {
            if (closed) throw new McpClientException(McpErrorCodes.CLOSED);
            if (directory != null) return directory;
            if (!registration.approved()) throw new McpClientException(McpErrorCodes.SERVER_NOT_APPROVED);
            McpSyncClient active = client;
            if (active == null) {
                active = factory.get();
                client = active;
            }
            List<McpSchema.Tool> remoteTools;
            try {
                if (!active.isInitialized()) active.initialize();
                remoteTools = active.listTools().tools();
            } catch (RuntimeException failure) {
                throw new McpClientException(McpErrorCodes.CONNECT_FAILED, failure);
            }
            McpDirectorySnapshot frozen = McpDirectorySnapshot.freeze(registration, remoteTools);
            directory = frozen;
            // 只记录服务器标识、目录版本与工具数量；不记录地址凭证、参数与远端原文。
            logger.info("MCP 目录已冻结: server={}, revision={}, exposed={}, rejected={}",
                    frozen.serverId(), frozen.revision(), frozen.exposedToolIds().size(), frozen.rejected().size());
            return frozen;
        }
    }

    /** 已冻结的目录；未连接时明确失败，不返回空目录。 */
    public McpDirectorySnapshot directory() {
        McpDirectorySnapshot frozen = directory;
        if (closed) throw new McpClientException(McpErrorCodes.CLOSED);
        if (frozen == null) throw new McpClientException(McpErrorCodes.NOT_CONNECTED);
        return frozen;
    }

    /**
     * 调用冻结目录中的工具，返回已登记映射器解释后的受控视图。
     * 未登记工具与已关闭客户端在发起远端请求之前拒绝；远端错误抛出而非返回空视图。
     */
    public Map<String, Object> call(String toolId, Map<String, Object> arguments) {
        Objects.requireNonNull(arguments);
        McpToolRegistration tool = directory().tool(toolId);
        McpSyncClient active = client;
        if (active == null) throw new McpClientException(McpErrorCodes.NOT_CONNECTED);
        McpSchema.CallToolResult raw;
        try {
            raw = active.callTool(new McpSchema.CallToolRequest(tool.remoteToolName(), arguments));
        } catch (RuntimeException failure) {
            throw new McpClientException(McpErrorCodes.REMOTE_CALL_FAILED, failure);
        }
        if (raw == null) throw new McpClientException(McpErrorCodes.REMOTE_CALL_FAILED);
        if (Boolean.TRUE.equals(raw.isError())) throw new McpClientException(McpErrorCodes.REMOTE_TOOL_ERROR);
        Map<String, Object> view;
        try {
            view = tool.mapper().map(remoteResult(raw));
        } catch (RuntimeException failure) {
            throw new McpClientException(McpErrorCodes.MAPPING_FAILED, failure);
        }
        if (view == null) throw new McpClientException(McpErrorCodes.MAPPING_FAILED);
        return Map.copyOf(view);
    }

    private static McpRemoteResult remoteResult(McpSchema.CallToolResult raw) {
        List<String> texts = new ArrayList<>();
        if (raw.content() != null) {
            for (McpSchema.Content content : raw.content()) {
                if (content instanceof McpSchema.TextContent text && text.text() != null) texts.add(text.text());
            }
        }
        Map<String, Object> structured = new LinkedHashMap<>();
        if (raw.structuredContent() instanceof Map<?, ?> map) {
            map.forEach((key, value) -> { if (key instanceof String name) structured.put(name, value); });
        }
        return new McpRemoteResult(texts, structured);
    }

    private static McpSyncClient build(McpServerRegistration registration, McpCredentialProvider credentials) {
        var transport = HttpClientStreamableHttpTransport.builder(registration.endpoint().toString())
                .endpoint(registration.mcpPath())
                .connectTimeout(registration.connectTimeout())
                .openConnectionOnStartup(false)
                // 凭证在此一次性写入授权头；不落到参数、结果、事件与日志。
                .httpRequestCustomizer((builder, method, uri, body, context) -> {
                    String authorization = credentials.authorization(registration.serverId());
                    if (authorization != null && !authorization.isBlank()) builder.header("Authorization", authorization);
                })
                .build();
        return McpClient.sync(transport)
                .requestTimeout(registration.requestTimeout())
                .initializationTimeout(registration.connectTimeout())
                // 固定反向请求策略：不声明 sampling/elicitation/roots，也不注册任何反向回调。
                .capabilities(McpReverseRequestPolicy.clientCapabilities())
                .clientInfo(new McpSchema.Implementation(CLIENT_NAME, CLIENT_VERSION))
                .build();
    }

    @Override
    public List<McpTool> listTools() {
        McpDirectorySnapshot frozen = directory();
        List<McpTool> tools = new ArrayList<>();
        for (String toolId : frozen.exposedToolIds()) tools.add(new RegisteredTool(this, frozen.tool(toolId)));
        return List.copyOf(tools);
    }

    @Override
    public String callTool(String toolName, String arguments) {
        Map<String, Object> parsed = arguments == null || arguments.isBlank()
                ? Map.of() : JSON.readValue(arguments, Map.class);
        return JSON.writeValueAsString(call(toolName, parsed));
    }

    @Override
    public CompletableFuture<String> callToolAsync(String toolName, String arguments) {
        return CompletableFuture.supplyAsync(() -> callTool(toolName, arguments));
    }

    /** 首版不登记资源能力：没有已登记的解释器，资源内容不能成为事实，故一律显式拒绝。 */
    @Override
    public List<McpResource> listResources() {
        throw new McpClientException(McpErrorCodes.RESOURCE_NOT_SUPPORTED);
    }

    @Override
    public String readResource(String resourceUri) {
        throw new McpClientException(McpErrorCodes.RESOURCE_NOT_SUPPORTED);
    }

    @Override
    public CompletableFuture<String> readResourceAsync(String resourceUri) {
        return CompletableFuture.supplyAsync(() -> readResource(resourceUri));
    }

    @Override
    public boolean isConnected() {
        return !closed && directory != null;
    }

    /** 幂等关闭：只释放框架自建的连接；外部注入的客户端保持不动。 */
    @Override
    public void close() {
        synchronized (lifecycle) {
            if (closed) return;
            closed = true;
            McpSyncClient active = client;
            client = null;
            directory = null;
            if (active != null && ownsClient) {
                try {
                    active.closeGracefully();
                } catch (RuntimeException failure) {
                    logger.warn("MCP 客户端关闭异常: server={}, code={}", registration.serverId(), failure.getClass().getSimpleName());
                }
            }
        }
    }

    /** 冻结目录内的工具视图；执行仍回到受控的 {@link #call} 路径。 */
    private record RegisteredTool(SpringAIMcpClientService client, McpToolRegistration registration) implements McpTool {

        @Override
        public String getName() {
            return registration.toolId();
        }

        @Override
        public String getDescription() {
            return registration.remoteToolName();
        }

        @Override
        public Map<String, Object> getInputSchema() {
            return registration.remoteInputSchema();
        }

        @Override
        public String execute(String arguments) {
            return client.callTool(registration.toolId(), arguments);
        }
    }
}
