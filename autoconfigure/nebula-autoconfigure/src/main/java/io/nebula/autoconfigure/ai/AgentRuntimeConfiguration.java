package io.nebula.autoconfigure.ai;

import io.nebula.ai.agent.api.*;
import io.nebula.ai.agent.context.AgentModelExecutor;
import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.event.RunEventChannel;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.MicrometerAgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.recovery.DefaultAgentRunRecovery;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.tool.ToolEffectStore;
import io.nebula.ai.spring.agent.SpringAiAgentRuntime;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import static io.nebula.autoconfigure.ai.AgentAutoConfiguration.*;

/** 可选类型仅在此条件隔离配置中出现；每次运行状态仍由 Runtime 创建。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "nebula.ai.agent", name = "enabled", havingValue = "true")
@ConditionalOnClass(name = {"io.nebula.ai.agent.api.AgentRuntime", "io.nebula.ai.spring.agent.SpringAiAgentRuntime",
        "org.springframework.ai.chat.client.advisor.ToolCallingAdvisor", "com.networknt.schema.Schema"})
class AgentRuntimeConfiguration {
    @Bean
    InitializingBean nebulaAgentSchemas(AgentProperties properties) {
        return () -> {
            properties.validate();
            ProtocolCodec.schemas(); // 初始化并编译本制品全部公共 Schema；业务 Schema 由任务注册器检查。
        };
    }

    @Bean(name = MODEL_POOL, destroyMethod = "close")
    @ConditionalOnMissingBean(name = MODEL_POOL)
    SourceExecutionPool nebulaAgentModelPool(AgentProperties properties) {
        properties.validate();
        return pool(properties.getModelPool());
    }

    @Bean(name = SOURCE_POOL, destroyMethod = "close")
    @ConditionalOnMissingBean(name = SOURCE_POOL)
    SourceExecutionPool nebulaAgentSourcePool(AgentProperties properties) {
        properties.validate();
        return pool(properties.getSourcePool());
    }

    @Bean(name = RAG_POOL, destroyMethod = "close")
    @ConditionalOnProperty(prefix = "nebula.ai.agent.rag-pool", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(name = RAG_POOL)
    SourceExecutionPool nebulaAgentRagPool(AgentProperties properties) {
        properties.validate();
        return pool(properties.getRagPool());
    }

    @Bean(name = DELIVERY_AUDIT)
    @ConditionalOnMissingBean(name = DELIVERY_AUDIT)
    BiConsumer<AgentEvent, RunEventChannel.Delivery> nebulaAgentDeliveryAudit() {
        var logger = LoggerFactory.getLogger(AgentRuntimeConfiguration.class);
        return (event, delivery) -> {
            if (delivery == RunEventChannel.Delivery.FAILED) {
                logger.warn("Agent event delivery failed; committed result remains available through the run store");
            }
        };
    }

    /**
     * 指标端口兜底（NB-08）：成员配置类先于外层 @Bean 方法注册，嵌套 {@link MetricsConfiguration} 在类路径有
     * Micrometer 且应用已注册 {@code MeterRegistry} 时先登记 {@link MicrometerAgentMetrics}，本 Bean 随即让位；
     * 否则装配 Noop，执行路径不感知差异。
     */
    @Bean
    @ConditionalOnMissingBean(AgentMetrics.class)
    AgentMetrics noopAgentMetrics() {
        return NoopAgentMetrics.INSTANCE;
    }

    /** 池水位表：与池同生命周期，上下文关闭时注销 Gauge，避免关闭后的池继续被注册表引用。 */
    @Bean(name = POOL_GAUGES)
    DisposableBean nebulaAgentPoolGauges(AgentMetrics metrics, @Qualifier(MODEL_POOL) SourceExecutionPool models,
                                         @Qualifier(SOURCE_POOL) SourceExecutionPool sources,
                                         @Qualifier(RAG_POOL) ObjectProvider<SourceExecutionPool> rag) {
        List<AutoCloseable> handles = new ArrayList<>();
        handles.add(metrics.registerPool(AgentMetrics.PoolRole.MODEL, models));
        handles.add(metrics.registerPool(AgentMetrics.PoolRole.SOURCE, sources));
        SourceExecutionPool ragPool = rag.getIfAvailable();
        if (ragPool != null) handles.add(metrics.registerPool(AgentMetrics.PoolRole.RAG, ragPool));
        return () -> { for (var handle : handles) handle.close(); };
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentModelExecutor.class)
    AgentModelExecutor nebulaAgentModelExecutor(AgentModelGateway gateway, ModelInputMeter meter,
                                               @Qualifier(MODEL_POOL) SourceExecutionPool models, AgentAttemptLedger ledger,
                                               AgentMetrics metrics, AgentProperties properties) {
        var pool = properties.getLedgerPool();
        return new AgentModelExecutor(gateway, meter, models, ledger, metrics, pool.getConcurrency(), pool.getQueueCapacity());
    }

    @Bean
    @ConditionalOnMissingBean(AgentRuntime.class)
    SpringAiAgentRuntime nebulaAgentRuntime(AgentTaskResolver tasks, AgentRunStore store, AgentEventSink events, AgentModelExecutor models,
            @Qualifier(SOURCE_POOL) SourceExecutionPool sources,
            @Qualifier(DELIVERY_AUDIT) BiConsumer<AgentEvent, RunEventChannel.Delivery> audit, AgentProperties properties,
            AgentMetrics metrics, ObjectProvider<ToolEffectStore> effectStores) {
        ToolEffectStore effects = properties.getControlledWrite().isEnabled() ? effectStores.getIfUnique() : null;
        return new SpringAiAgentRuntime(tasks, models, store, sources, events, audit,
                properties.getEvents().getCapacity(), properties.getEvents().getDrainTimeout(), metrics, effects);
    }

    @Bean
    @ConditionalOnMissingBean(AgentRunRecovery.class)
    DefaultAgentRunRecovery nebulaAgentRunRecovery(AgentRecoveryStore store, AgentRecoveryPolicyResolver policies, AgentEventSink events,
            @Qualifier(SOURCE_POOL) SourceExecutionPool sources,
            @Qualifier(DELIVERY_AUDIT) BiConsumer<AgentEvent, RunEventChannel.Delivery> audit, AgentProperties properties,
            AgentMetrics metrics) {
        return new DefaultAgentRunRecovery(store, policies, sources, events, audit,
                properties.getEvents().getDrainTimeout(), metrics);
    }

    /**
     * Micrometer 实现只在类路径有 {@code MeterRegistry} 且应用已注册该 Bean 时装配；不额外设开关，
     * 有注册表即输出（消费方通过 Actuator 采集）。缺类时本嵌套配置整体跳过，外层兜底 Noop。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class MetricsConfiguration {
        @Bean
        @ConditionalOnBean(io.micrometer.core.instrument.MeterRegistry.class)
        @ConditionalOnMissingBean(AgentMetrics.class)
        AgentMetrics micrometerAgentMetrics(io.micrometer.core.instrument.MeterRegistry registry) {
            return new MicrometerAgentMetrics(registry);
        }
    }

    @Bean
    SmartInitializingSingleton nebulaAgentWiringCheck(ListableBeanFactory beans, AgentProperties properties) {
        return () -> {
            single(beans, AgentTaskResolver.class); single(beans, AgentModelGateway.class); single(beans, ModelInputMeter.class);
            single(beans, AgentRunStore.class); single(beans, AgentRecoveryStore.class);
            single(beans, AgentRecoveryPolicyResolver.class); single(beans, AgentEventSink.class);
            single(beans, AgentAttemptLedger.class); single(beans, AgentMetrics.class);
            if (properties.getControlledWrite().isEnabled()) single(beans, ToolEffectStore.class);
            if (!(single(beans, AgentRuntime.class) instanceof SpringAiAgentRuntime)) {
                throw new IllegalStateException("AGENT_RUNTIME_NOT_SUPPORTED");
            }
            if (!(single(beans, AgentRunRecovery.class) instanceof DefaultAgentRunRecovery)) {
                throw new IllegalStateException("AGENT_RECOVERY_NOT_SUPPORTED");
            }
            single(beans, AgentModelExecutor.class);
            SourceExecutionPool models = requiredPool(beans, MODEL_POOL);
            SourceExecutionPool sources = requiredPool(beans, SOURCE_POOL);
            if (models == sources) throw new IllegalStateException("AGENT_POOLS_MUST_BE_DISTINCT");
            if (properties.getRagPool().isEnabled()) {
                SourceExecutionPool rag = requiredPool(beans, RAG_POOL);
                if (rag == models || rag == sources) throw new IllegalStateException("AGENT_POOLS_MUST_BE_DISTINCT");
            }
        };
    }

    private static SourceExecutionPool pool(AgentProperties.Pool properties) {
        return new SourceExecutionPool(properties.getConcurrency(), properties.getQueueCapacity());
    }

    private static SourceExecutionPool requiredPool(ListableBeanFactory beans, String name) {
        SourceExecutionPool pool = beans.getBean(name, SourceExecutionPool.class);
        if (pool.isShutdown()) throw new IllegalStateException("AGENT_POOL_ALREADY_CLOSED: " + name);
        return pool;
    }

    private static <T> T single(ListableBeanFactory beans, Class<T> type) {
        var candidates = beans.getBeansOfType(type);
        if (candidates.size() != 1) {
            throw new IllegalStateException("AGENT_SINGLE_PORT_REQUIRED: " + type.getSimpleName() + " count=" + candidates.size());
        }
        return candidates.values().iterator().next();
    }
}
