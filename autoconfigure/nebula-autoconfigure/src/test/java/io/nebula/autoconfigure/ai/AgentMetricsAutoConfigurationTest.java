package io.nebula.autoconfigure.ai;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.api.AgentEventSink;
import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.api.AgentRecoveryPolicyResolver;
import io.nebula.ai.agent.api.AgentRecoveryStore;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.api.AgentTaskResolver;
import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.agent.metrics.AgentMetrics;
import io.nebula.ai.agent.metrics.MicrometerAgentMetrics;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static io.nebula.autoconfigure.ai.AgentAutoConfiguration.POOL_GAUGES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * NB-08 指标装配六类：关闭、启用、缺类、缺 Bean、多实现、关闭资源。
 * <p>
 * 与 {@link RagR4ConditionTest} 同一套条件，验证 Agent 侧不因 Boot 自动配置顺序静默退化为 Noop。
 */
class AgentMetricsAutoConfigurationTest {
    private static final List<Class<?>> PORTS = List.of(AgentTaskResolver.class, AgentModelGateway.class,
            ModelInputMeter.class, AgentRunStore.class, AgentRecoveryStore.class,
            AgentRecoveryPolicyResolver.class, AgentEventSink.class, AgentAttemptLedger.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class));

    private ApplicationContextRunner enabled() {
        var configured = runner.withPropertyValues("nebula.ai.agent.enabled=true");
        for (Class<?> type : PORTS) configured = addPort(configured, type);
        return configured;
    }

    private static <T> ApplicationContextRunner addPort(ApplicationContextRunner runner, Class<T> type) {
        return runner.withBean(type.getSimpleName(), type, () -> {
            T port = mock(type);
            if (port instanceof ModelInputMeter meter) when(meter.id()).thenReturn("test-only-meter");
            return port;
        });
    }

    /** 关闭：不装配指标端口，也不注册池水位表。 */
    @Test
    void disabledRegistersNoMetricsPortAndNoPoolGauges() {
        runner.withUserConfiguration(MeterRegistryBean.class).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(AgentMetrics.class);
            assertThat(context.containsBean(POOL_GAUGES)).isFalse();
            assertThat(context.getBean(MeterRegistry.class).getMeters()).isEmpty();
        });
    }

    /** 启用：类路径有 Micrometer 且应用已注册 MeterRegistry 时输出真实实现，并登记模型池与来源池水位。 */
    @Test
    void enabledWithMeterRegistryUsesMicrometerAndRegistersPoolGauges() {
        enabled().withUserConfiguration(MeterRegistryBean.class).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentMetrics.class);
            assertThat(context.getBean(AgentMetrics.class)).isExactlyInstanceOf(MicrometerAgentMetrics.class);
            assertThat(context.containsBean(POOL_GAUGES)).isTrue();
            var registry = context.getBean(MeterRegistry.class);
            assertThat(registry.find(MicrometerAgentMetrics.POOL_ACTIVE).gauges())
                    .extracting(gauge -> gauge.getId().getTag("pool")).containsExactlyInAnyOrder("model", "source");
            assertThat(registry.find(MicrometerAgentMetrics.POOL_QUEUED).gauges())
                    .extracting(gauge -> gauge.getId().getTag("pool")).containsExactlyInAnyOrder("model", "source");
        });
    }

    /** 启用 RAG 池时水位表补第三条，且读的是真实池而非快照。 */
    @Test
    void ragPoolWhenEnabledGetsItsOwnGaugesReadingTheLivePool() {
        enabled().withUserConfiguration(MeterRegistryBean.class)
                .withPropertyValues("nebula.ai.agent.rag-pool.enabled=true").run(context -> {
            var registry = context.getBean(MeterRegistry.class);
            assertThat(registry.find(MicrometerAgentMetrics.POOL_ACTIVE).gauges())
                    .extracting(gauge -> gauge.getId().getTag("pool")).containsExactlyInAnyOrder("model", "source", "rag");
            var gauge = registry.find(MicrometerAgentMetrics.POOL_QUEUED).tag("pool", "rag").gauge();
            assertThat(gauge).isNotNull();
            assertThat(gauge.value()).isZero();
        });
    }

    /** 缺类：Micrometer 不在类路径时上下文照常启动，指标退化为 Noop。 */
    @Test
    void micrometerClassAbsentStartsWithNoopMetrics() {
        enabled().withClassLoader(new FilteredClassLoader(MeterRegistry.class)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentMetrics.class);
            assertThat(context.getBean(AgentMetrics.class)).isSameAs(NoopAgentMetrics.INSTANCE);
            assertThat(context.containsBean(POOL_GAUGES)).isTrue();
        });
    }

    /** 缺 Bean：类在但应用没有 MeterRegistry 时不自建注册表。 */
    @Test
    void meterRegistryBeanAbsentStartsWithNoopMetrics() {
        enabled().run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentMetrics.class);
            assertThat(context.getBean(AgentMetrics.class)).isSameAs(NoopAgentMetrics.INSTANCE);
            assertThat(context).doesNotHaveBean(MeterRegistry.class);
        });
    }

    /** Boot 自身注册 MeterRegistry 时同样命中真实实现：afterName 顺序回归。 */
    @Test
    void bootMeterRegistryAutoConfigurationStillYieldsMicrometerMetrics() {
        enabled().withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
                        SimpleMetricsExportAutoConfiguration.class, CompositeMeterRegistryAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(AgentMetrics.class)).isExactlyInstanceOf(MicrometerAgentMetrics.class);
                });
    }

    /** 多实现（应用自带）：用户 Bean 优先，框架两个候选都让位。 */
    @Test
    void applicationMetricsBeanTakesPrecedenceOverBothFrameworkCandidates() {
        AgentMetrics custom = stubMetrics();
        enabled().withUserConfiguration(MeterRegistryBean.class)
                .withBean("applicationMetrics", AgentMetrics.class, () -> custom).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentMetrics.class);
            assertThat(context.getBean(AgentMetrics.class)).isSameAs(custom);
        });
    }

    /** 多实现（重复）：两个候选并存时启动失败，不留由容器随机挑一个的余地。 */
    @Test
    void duplicateMetricsBeansFailStartup() {
        enabled().withBean("firstMetrics", AgentMetrics.class, AgentMetricsAutoConfigurationTest::stubMetrics)
                .withBean("secondMetrics", AgentMetrics.class, AgentMetricsAutoConfigurationTest::stubMetrics,
                        definition -> definition.setPrimary(true))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("AGENT_SINGLE_PORT_REQUIRED"));
    }

    /** 关闭资源：上下文关闭后注册表不再持有已停机池的水位表。 */
    @Test
    void contextCloseRemovesPoolGaugesFromApplicationOwnedRegistry() {
        var registry = new SimpleMeterRegistry();
        try {
            enabled().withPropertyValues("nebula.ai.agent.rag-pool.enabled=true")
                    .withBean("externalMeterRegistry", MeterRegistry.class, () -> registry,
                            definition -> definition.setDestroyMethodName(""))
                    .run(context -> assertThat(registry.find(MicrometerAgentMetrics.POOL_ACTIVE).gauges()).hasSize(3));
            assertThat(registry.find(MicrometerAgentMetrics.POOL_ACTIVE).gauges()).isEmpty();
            assertThat(registry.find(MicrometerAgentMetrics.POOL_QUEUED).gauges()).isEmpty();
        } finally {
            registry.close();
        }
    }

    /** 替身与正式端口同契约：registerPool 必须返回可关闭句柄，否则上下文关闭时会掩盖真实实现的缺陷。 */
    private static AgentMetrics stubMetrics() {
        AgentMetrics metrics = mock(AgentMetrics.class);
        when(metrics.registerPool(any(), any())).thenReturn(() -> { });
        return metrics;
    }

    @Configuration(proxyBeanMethods = false)
    static class MeterRegistryBean {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }
}
