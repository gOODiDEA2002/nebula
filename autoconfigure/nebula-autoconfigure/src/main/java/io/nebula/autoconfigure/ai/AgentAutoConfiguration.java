package io.nebula.autoconfigure.ai;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/** 外层不引用可选 Agent/SDK 类型；显式启用缺库时失败，默认关闭只绑定纯配置值。 */
// afterName: 与 RagAutoConfiguration 同理，须在 Boot 注册 MeterRegistry 之后求值 @ConditionalOnBean(MeterRegistry)，否则静默退化为 Noop。
@AutoConfiguration(afterName = "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration")
@EnableConfigurationProperties(AgentProperties.class)
@Import(AgentRuntimeConfiguration.class)
public class AgentAutoConfiguration {
    public static final String MODEL_POOL = "nebulaAgentModelPool";
    public static final String SOURCE_POOL = "nebulaAgentSourcePool";
    public static final String RAG_POOL = "nebulaAgentRagPool";
    public static final String DELIVERY_AUDIT = "nebulaAgentDeliveryAudit";
    public static final String POOL_GAUGES = "nebulaAgentPoolGauges";

    @Bean
    static BeanFactoryPostProcessor nebulaAgentDependencyCheck(Environment environment) {
        return factory -> {
            boolean enabled = enabled(environment, "nebula.ai.agent.enabled");
            boolean ragEnabled = enabled(environment, "nebula.ai.agent.rag-pool.enabled");
            if (!enabled) return;
            require(factory.getBeanClassLoader(), "io.nebula.ai.agent.api.AgentRuntime");
            require(factory.getBeanClassLoader(), "io.nebula.ai.spring.agent.SpringAiAgentRuntime");
            require(factory.getBeanClassLoader(), "org.springframework.ai.chat.client.advisor.ToolCallingAdvisor");
            require(factory.getBeanClassLoader(), "com.networknt.schema.Schema");
            if (ragEnabled) {
                require(factory.getBeanClassLoader(), "io.nebula.ai.rag.evidence.RagExecutionContext");
                require(factory.getBeanClassLoader(), "io.nebula.ai.spring.agent.AgentRagExecutionContexts");
            }
        };
    }

    private static boolean enabled(Environment environment, String key) {
        String value = environment.getProperty(key);
        if (value == null || "false".equalsIgnoreCase(value)) return false;
        if ("true".equalsIgnoreCase(value)) return true;
        // Binder 会接受 yes/on/1，但条件配置只匹配 true；禁止属性与实际装配状态分离。
        throw new IllegalArgumentException("INVALID_AGENT_BOOLEAN: " + key);
    }

    private static void require(ClassLoader loader, String className) {
        if (!ClassUtils.isPresent(className, loader)) {
            throw new IllegalStateException("AGENT_DEPENDENCY_REQUIRED: " + className);
        }
    }
}
