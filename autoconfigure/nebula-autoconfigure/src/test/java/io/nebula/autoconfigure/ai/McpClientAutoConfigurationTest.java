package io.nebula.autoconfigure.ai;

import io.modelcontextprotocol.client.McpSyncClient;
import io.nebula.ai.core.mcp.McpClientService;
import io.nebula.ai.core.mcp.McpResource;
import io.nebula.ai.core.mcp.McpTool;
import io.nebula.ai.spring.mcp.McpCredentialProvider;
import io.nebula.ai.spring.mcp.McpErrorCodes;
import io.nebula.ai.spring.mcp.McpRemoteResult;
import io.nebula.ai.spring.mcp.McpResultMapper;
import io.nebula.ai.spring.mcp.McpServerRegistration;
import io.nebula.ai.spring.mcp.McpToolRegistration;
import io.nebula.ai.spring.mcp.SpringAIMcpClientService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * NB-07 MCP 客户端装配的启动场景：默认关闭、显式开启、缺类降级、多实现拒绝、关闭释放。
 * <p>
 * 与 {@link AgentMetricsAutoConfigurationTest} 同一套条件写法。这里只验装配与拒绝，
 * 不建立真实连接：真实协议行为在 nebula-ai-spring 的契约测试里跑本地真实 MCP 服务器。
 */
class McpClientAutoConfigurationTest {

    /** 向量后端会在 Bean 创建时连后端，这里一律挡掉，只留 MCP 装配路径。 */
    private static final Class<?>[] VECTOR_BACKENDS = { ChromaApi.class, QdrantVectorStore.class };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AIAutoConfiguration.class))
            .withUserConfiguration(MockModels.class)
            .withClassLoader(new FilteredClassLoader(VECTOR_BACKENDS))
            .withPropertyValues("nebula.ai.enabled=true");

    private ApplicationContextRunner enabled() {
        return runner.withPropertyValues("nebula.ai.mcp.client.enabled=true");
    }

    /** 默认关闭：不写开关时既没有客户端，也没有装配检查。 */
    @Test
    void disabledByDefaultRegistersNoClient() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(McpClientService.class);
            assertThat(context).doesNotHaveBean("nebulaMcpClientWiringCheck");
        });
    }

    /** 显式开启：应用提供已登记服务器时装配真实实现，且启动阶段不建连。 */
    @Test
    void enabledWithSingleRegistrationBuildsRealClientWithoutConnecting() {
        enabled().withBean("registration", McpServerRegistration.class, () -> registration("assembly-server"))
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(McpClientService.class);
                    McpClientService client = context.getBean(McpClientService.class);
                    assertThat(client).isExactlyInstanceOf(SpringAIMcpClientService.class);
                    // 未连接前调用工具必须显式失败，证明装配没有偷偷建连也没有伪造目录
                    assertThatThrownBy(() -> ((SpringAIMcpClientService) client).call("echo", Map.of()))
                            .hasMessageContaining(McpErrorCodes.NOT_CONNECTED);
                });
    }

    /** 显式开启但未登记服务器：启动失败，不静默装配一个连不上任何服务器的客户端。 */
    @Test
    void enabledWithoutRegistrationFailsStartup() {
        enabled().run(context -> assertThat(context).hasFailed().getFailure()
                .hasStackTraceContaining("MCP_SINGLE_REGISTRATION_REQUIRED: count=0"));
    }

    /** 多个登记并存：启动失败，不由容器随机挑一个服务器去连。 */
    @Test
    void multipleRegistrationsFailStartup() {
        enabled().withBean("first", McpServerRegistration.class, () -> registration("first-server"))
                .withBean("second", McpServerRegistration.class, () -> registration("second-server"))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("MCP_SINGLE_REGISTRATION_REQUIRED: count=2"));
    }

    /** 配置文件里的服务器地址不再生效：显式拒绝，避免运维以为已连到该地址。 */
    @Test
    void configuredServerUrlFailsStartup() {
        enabled().withBean("registration", McpServerRegistration.class, () -> registration("assembly-server"))
                .withPropertyValues("nebula.ai.mcp.client.server-url=http://127.0.0.1:1/mcp")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("MCP_CLIENT_URL_NOT_SUPPORTED"));
    }

    /** 缺类降级：类路径没有 MCP SDK 时上下文照常启动，只是没有 MCP 客户端。 */
    @Test
    void sdkClassAbsentStartsWithoutClient() {
        enabled().withBean("registration", McpServerRegistration.class, () -> registration("assembly-server"))
                .withClassLoader(new FilteredClassLoader(ChromaApi.class, QdrantVectorStore.class,
                        McpSyncClient.class))
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(McpClientService.class));
    }

    /** 多实现（应用自带）：用户 Bean 优先，框架候选让位。 */
    @Test
    void applicationClientBeanTakesPrecedence() {
        McpClientService custom = new StubClientService();
        enabled().withBean("applicationClient", McpClientService.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(McpClientService.class);
                    assertThat(context.getBean(McpClientService.class)).isSameAs(custom);
                });
    }

    /** 多实现（重复）：两个候选并存时启动失败，不留由容器随机挑一个的余地。 */
    @Test
    void duplicateClientBeansFailStartup() {
        enabled().withBean("firstClient", McpClientService.class, StubClientService::new)
                .withBean("secondClient", McpClientService.class, StubClientService::new,
                        definition -> definition.setPrimary(true))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("MCP_SINGLE_CLIENT_REQUIRED: count=2"));
    }

    /** 关闭：上下文关闭时释放框架自建客户端，关闭后的调用明确失败。 */
    @Test
    void contextCloseClosesFrameworkOwnedClient() {
        var closed = new java.util.concurrent.atomic.AtomicReference<SpringAIMcpClientService>();
        enabled().withBean("registration", McpServerRegistration.class, () -> registration("assembly-server"))
                .run(context -> closed.set(context.getBean(SpringAIMcpClientService.class)));
        assertThatThrownBy(() -> closed.get().call("echo", Map.of()))
                .hasMessageContaining(McpErrorCodes.CLOSED);
    }

    /** 凭证提供者可选：应用提供时被采纳，未提供时按显式无凭证装配。 */
    @Test
    void credentialProviderIsOptionalAndApplicationSuppliedWhenPresent() {
        AtomicBoolean consulted = new AtomicBoolean();
        McpCredentialProvider provider = serverId -> {
            consulted.set(true);
            return null;
        };
        enabled().withBean("registration", McpServerRegistration.class, () -> registration("assembly-server"))
                .withBean("credentials", McpCredentialProvider.class, () -> provider)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(McpClientService.class);
                    // 装配阶段不建连，因此凭证此时不应被读取
                    assertThat(consulted).isFalse();
                });
    }

    private static McpServerRegistration registration(String serverId) {
        McpResultMapper mapper = new McpResultMapper() {
            @Override
            public String version() {
                return "assembly-v1";
            }

            @Override
            public Map<String, Object> map(McpRemoteResult result) {
                return Map.of("text", String.join("", result.textContents()));
            }
        };
        var tool = new McpToolRegistration("echo", "echo",
                Map.of("type", "object", "properties", Map.of()), mapper);
        // 回环地址只用于证明装配阶段不建连，不指向任何真实 MCP 服务器
        return new McpServerRegistration(serverId, URI.create("http://127.0.0.1:1"), "/mcp", true,
                Duration.ofSeconds(1), Duration.ofSeconds(1), List.of(tool));
    }

    /** 应用自带实现的替身：只用于占位与重复检测，不做任何远端交互。 */
    static class StubClientService implements McpClientService {
        @Override
        public List<McpTool> listTools() {
            return List.of();
        }

        @Override
        public String callTool(String toolName, String arguments) {
            return "";
        }

        @Override
        public CompletableFuture<String> callToolAsync(String toolName, String arguments) {
            return CompletableFuture.completedFuture("");
        }

        @Override
        public List<McpResource> listResources() {
            return List.of();
        }

        @Override
        public String readResource(String resourceUri) {
            return "";
        }

        @Override
        public CompletableFuture<String> readResourceAsync(String resourceUri) {
            return CompletableFuture.completedFuture("");
        }

        @Override
        public boolean isConnected() {
            return false;
        }

        @Override
        public void close() {
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class MockModels {

        @Bean
        EmbeddingModel embeddingModel() {
            EmbeddingModel model = mock(EmbeddingModel.class);
            when(model.dimensions()).thenReturn(1024);
            return model;
        }

        @Bean
        ChatModel chatModel() {
            return mock(ChatModel.class);
        }

        @Bean
        ChatClient.Builder chatClientBuilder() {
            ChatClient.Builder builder = mock(ChatClient.Builder.class);
            when(builder.build()).thenReturn(mock(ChatClient.class));
            return builder;
        }

        @Bean
        VectorStore vectorStore() {
            return mock(VectorStore.class);
        }
    }
}
