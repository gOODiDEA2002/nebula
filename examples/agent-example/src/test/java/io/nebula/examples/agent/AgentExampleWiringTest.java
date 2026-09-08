package io.nebula.examples.agent;

import io.nebula.ai.agent.api.AgentRunRecovery;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.api.AgentRuntime;
import io.nebula.autoconfigure.ai.AgentAutoConfiguration;
import io.nebula.examples.agent.port.InMemoryRunStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 准入检查：开关默认关；开关打开后八个应用端口必须齐备且各只有一个，缺、重都在启动期失败。
 */
class AgentExampleWiringTest {

    private final ExampleFixture fixture = new ExampleFixture();

    @Test
    @DisplayName("八个端口齐备时装配成功，运行时与恢复器都可用")
    void allPortsPresentWiresRuntime() {
        fixture.runner().run(application -> {
            assertThat(application).hasNotFailed();
            assertThat(application).hasSingleBean(AgentRuntime.class);
            assertThat(application).hasSingleBean(AgentRunRecovery.class);
        });
    }

    @Test
    @DisplayName("缺少运行存储端口时启动失败，失败信息指名缺的是 AgentRunStore")
    void missingPortFailsFast() {
        // 实测行为：八个端口都被运行时或模型执行器构造函数注入，缺一个会先在依赖注入阶段失败，
        // 因此看到的是 Spring 的 NoSuchBeanDefinitionException，而不是 AGENT_SINGLE_PORT_REQUIRED。
        // 两者都在启动期失败且点名了缺失类型，但稳定错误码在「缺端口」这条路径上取不到。
        fixture.runnerWithoutRunStore().run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure())
                    .hasStackTraceContaining("io.nebula.ai.agent.api.AgentRunStore");
        });
    }

    @Test
    @DisplayName("同一端口注册两个实现时启动失败，错误码为 AGENT_SINGLE_PORT_REQUIRED")
    void duplicatePortFailsWithStableCode() {
        // 注册两个 AgentRunStore，其中一个标 primary 让依赖注入能通过，
        // 这样才会走到自动装配的准入检查并拿到稳定错误码。
        fixture.runnerWithoutRunStore()
                .withBean("primaryRunStore", AgentRunStore.class, () -> fixture.store,
                        definition -> definition.setPrimary(true))
                .withBean("shadowRunStore", AgentRunStore.class, InMemoryRunStore::new)
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure())
                            .hasStackTraceContaining("AGENT_SINGLE_PORT_REQUIRED: AgentRunStore count=2");
                });
    }

    @Test
    @DisplayName("nebula.ai.agent.enabled 默认为 false，不装配任何 Agent 运行时")
    void disabledByDefault() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class))
                .run(application -> {
                    assertThat(application).hasNotFailed();
                    assertThat(application).doesNotHaveBean(AgentRuntime.class);
                });
    }
}
