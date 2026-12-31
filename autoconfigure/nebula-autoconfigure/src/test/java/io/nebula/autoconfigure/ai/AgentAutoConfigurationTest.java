package io.nebula.autoconfigure.ai;

import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.api.AgentEventSink;
import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.api.AgentRecoveryPolicyResolver;
import io.nebula.ai.agent.api.AgentRecoveryStore;
import io.nebula.ai.agent.api.AgentRunRecovery;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.api.AgentRuntime;
import io.nebula.ai.agent.api.AgentTaskResolver;
import io.nebula.ai.agent.context.AgentModelExecutor;
import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.recovery.DefaultAgentRunRecovery;
import io.nebula.ai.rag.pipeline.RagPipeline;
import io.nebula.ai.rag.pipeline.HybridRetrievalEngine;
import io.nebula.ai.rag.retriever.Retriever;
import io.nebula.ai.rag.retriever.VectorStoreRetriever;
import io.nebula.ai.spring.agent.SpringAiAgentRuntime;
import io.nebula.ai.agent.tool.ToolEffectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Stream;

import static io.nebula.autoconfigure.ai.AgentAutoConfiguration.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 直接消费正式配置，测试替身只提供应用端口，不复制 Runtime 或创建独立探针。 */
class AgentAutoConfigurationTest {
    private static final List<Class<?>> PORTS = List.of(AgentTaskResolver.class, AgentModelGateway.class,
            ModelInputMeter.class, AgentRunStore.class, AgentRecoveryStore.class,
            AgentRecoveryPolicyResolver.class, AgentEventSink.class, AgentAttemptLedger.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentAutoConfiguration.class));

    static Stream<Class<?>> requiredPorts() { return PORTS.stream(); }
    static Stream<Class<?>> frameworkComponents() { return Stream.of(AgentRuntime.class, AgentRunRecovery.class, AgentModelExecutor.class); }

    private ApplicationContextRunner enabledWithout(Class<?> omitted) {
        var configured = runner.withPropertyValues("nebula.ai.agent.enabled=true");
        for (Class<?> type : PORTS) {
            if (type != omitted) configured = addPort(configured, type);
        }
        return configured;
    }

    private static <T> ApplicationContextRunner addPort(ApplicationContextRunner runner, Class<T> type) {
        return runner.withBean(type.getSimpleName(), type, () -> {
            T port = mock(type);
            if (port instanceof ModelInputMeter meter) when(meter.id()).thenReturn("test-only-meter");
            return port;
        });
    }

    @Test
    void defaultDisabledDoesNotCreateResourcesOrRequirePorts() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentProperties.class);
            assertThat(context.getBean(AgentProperties.class).isEnabled()).isFalse();
            assertThat(context).doesNotHaveBean(AgentRuntime.class).doesNotHaveBean(AgentRunRecovery.class)
                    .doesNotHaveBean(AgentModelExecutor.class).doesNotHaveBean(SourceExecutionPool.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"io.nebula.ai.agent", "io.nebula.ai.spring.agent", "org.springframework.ai", "com.networknt.schema", "io.nebula.ai.rag"})
    void disabledWithoutOptionalLibrariesDoesNotLoadTypedConfiguration(String hiddenPackage) {
        runner.withPropertyValues("nebula.ai.agent.enabled=false")
                .withClassLoader(new FilteredClassLoader(hiddenPackage)).run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.containsBean(MODEL_POOL)).isFalse();
                    assertThat(context.containsBean(SOURCE_POOL)).isFalse();
                    assertThat(context.containsBean(RAG_POOL)).isFalse();
                });
    }

    @Test
    void enabledCreatesExactlyOneFormalRuntimeAndNoDefaultBusinessDependencies() {
        enabledWithout(null).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentRuntime.class)
                    .hasSingleBean(AgentModelExecutor.class).hasSingleBean(AgentRunRecovery.class);
            assertThat(context.getBean(AgentRuntime.class)).isExactlyInstanceOf(SpringAiAgentRuntime.class);
            assertThat(context.getBean(AgentRunRecovery.class)).isExactlyInstanceOf(DefaultAgentRunRecovery.class);
            assertThat(context.getBeansOfType(SourceExecutionPool.class)).containsOnlyKeys(MODEL_POOL, SOURCE_POOL);
            assertThat(context).doesNotHaveBean(RagPipeline.class).doesNotHaveBean(Retriever.class);
            verifyNoInteractions(context.getBean(AgentTaskResolver.class), context.getBean(AgentModelGateway.class),
                    context.getBean(AgentRunStore.class), context.getBean(AgentRecoveryStore.class), context.getBean(AgentEventSink.class),
                    context.getBean(AgentAttemptLedger.class));
        });
    }

    @Test
    void controlledWriteIsOptInAndRequiresExactlyOneEffectStore() {
        enabledWithout(null).withPropertyValues("nebula.ai.agent.controlled-write.enabled=true")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("AGENT_SINGLE_PORT_REQUIRED: ToolEffectStore"));
        enabledWithout(null).withPropertyValues("nebula.ai.agent.controlled-write.enabled=true")
                .withBean(ToolEffectStore.class, () -> mock(ToolEffectStore.class))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AgentRuntime.class));
        enabledWithout(null).withPropertyValues("nebula.ai.agent.controlled-write.enabled=true")
                .withBean("effectOne", ToolEffectStore.class, () -> mock(ToolEffectStore.class))
                .withBean("effectTwo", ToolEffectStore.class, () -> mock(ToolEffectStore.class))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("AGENT_SINGLE_PORT_REQUIRED: ToolEffectStore"));
    }

    @ParameterizedTest
    @MethodSource("requiredPorts")
    void eachMissingApplicationPortFailsStartup(Class<?> omitted) {
        enabledWithout(omitted).run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @MethodSource("requiredPorts")
    void duplicateApplicationPortsFailEvenWhenOneIsPrimary(Class<?> type) {
        duplicatePort(enabledWithout(null), type).run(context -> assertThat(context).hasFailed()
                .getFailure().hasStackTraceContaining("AGENT_SINGLE_PORT_REQUIRED"));
    }

    private static <T> ApplicationContextRunner duplicatePort(ApplicationContextRunner runner, Class<T> type) {
        return runner.withBean("duplicatePort", type, () -> {
            T value = mock(type);
            if (value instanceof ModelInputMeter meter) when(meter.id()).thenReturn("test-only-meter");
            return value;
        }, definition -> definition.setPrimary(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"io.nebula.ai.agent", "io.nebula.ai.spring.agent", "org.springframework.ai.chat.client.advisor", "com.networknt.schema"})
    void explicitEnableWithoutRequiredLibraryFailsClearly(String hiddenPackage) {
        runner.withPropertyValues("nebula.ai.agent.enabled=true")
                .withClassLoader(new FilteredClassLoader(hiddenPackage)).run(context -> assertThat(context)
                        .hasFailed().getFailure().hasStackTraceContaining("AGENT_DEPENDENCY_REQUIRED"));
    }

    @Test
    void ragIsOptionalButExplicitRagPoolEnableRequiresItsLibrary() {
        enabledWithout(null).withClassLoader(new FilteredClassLoader("io.nebula.ai.rag"))
                .run(context -> assertThat(context).hasNotFailed());
        enabledWithout(null).withPropertyValues("nebula.ai.agent.rag-pool.enabled=true")
                .withClassLoader(new FilteredClassLoader("io.nebula.ai.rag"))
                .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("AGENT_DEPENDENCY_REQUIRED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"model-pool.concurrency=0", "model-pool.concurrency=257", "source-pool.queue-capacity=-1",
            "source-pool.queue-capacity=65537", "rag-pool.concurrency=0", "events.capacity=0", "events.capacity=1025",
            "events.drain-timeout=-1ms", "events.drain-timeout=5001ms", "ledger-pool.concurrency=0", "ledger-pool.queue-capacity=-1"})
    void invalidResourceBoundsFailBeforeUse(String property) {
        enabledWithout(null).withPropertyValues("nebula.ai.agent.rag-pool.enabled=true", "nebula.ai.agent." + property)
                .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("INVALID_AGENT_"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"enabled=typo", "enabled=yes", "enabled=on", "enabled=1",
            "rag-pool.enabled=yes", "enabeld=true", "events.capcity=4", "model-pool.concurrency=wrong"})
    void malformedOrUnknownConfigurationIsNotSilentlyIgnored(String property) {
        runner.withPropertyValues("nebula.ai.agent." + property).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void resourcePropertiesAreBoundAndRagResourcesDoNotRegisterAnotherPipeline() {
        enabledWithout(null).withPropertyValues("nebula.ai.agent.model-pool.concurrency=2",
                "nebula.ai.agent.model-pool.queue-capacity=0", "nebula.ai.agent.source-pool.concurrency=3",
                "nebula.ai.agent.rag-pool.enabled=true", "nebula.ai.agent.rag-pool.queue-capacity=7",
                "nebula.ai.agent.ledger-pool.concurrency=5", "nebula.ai.agent.ledger-pool.queue-capacity=11",
                "nebula.ai.agent.events.capacity=17", "nebula.ai.agent.events.drain-timeout=250ms").run(context -> {
            assertThat(context).hasNotFailed();
            var properties = context.getBean(AgentProperties.class);
            assertThat(properties.getModelPool().getConcurrency()).isEqualTo(2);
            assertThat(properties.getModelPool().getQueueCapacity()).isZero();
            assertThat(properties.getSourcePool().getConcurrency()).isEqualTo(3);
            assertThat(properties.getLedgerPool().getConcurrency()).isEqualTo(5);
            assertThat(properties.getLedgerPool().getQueueCapacity()).isEqualTo(11);
            assertThat(properties.getRagPool().getQueueCapacity()).isEqualTo(7);
            assertThat(properties.getEvents().getCapacity()).isEqualTo(17);
            assertThat(properties.getEvents().getDrainTimeout()).isEqualTo(Duration.ofMillis(250));
            assertThat(context.getBeansOfType(SourceExecutionPool.class)).containsOnlyKeys(MODEL_POOL, SOURCE_POOL, RAG_POOL);
            assertThat(context).doesNotHaveBean(RagPipeline.class).doesNotHaveBean(Retriever.class);
        });
    }

    @Test
    void configuredModelConcurrencyAndZeroQueueAreActuallyEnforced() {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        enabledWithout(null).withPropertyValues("nebula.ai.agent.model-pool.concurrency=2",
                "nebula.ai.agent.model-pool.queue-capacity=0").run(context -> {
            var pool = context.getBean(MODEL_POOL, SourceExecutionPool.class);
            Runnable work = () -> { started.countDown(); try {
                release.await();
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); } };
            try {
                pool.execute(work);
                pool.execute(work);
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.active()).isEqualTo(2);
                assertThat(pool.queued()).isZero();
                assertThatThrownBy(() -> pool.execute(work)).isInstanceOf(RejectedExecutionException.class);
            } finally { release.countDown(); }
        });
    }

    @Test
    void failedStartupClosesAlreadyCreatedFrameworkPools() {
        var created = new CopyOnWriteArrayList<SourceExecutionPool>();
        enabledWithout(AgentEventSink.class).withBean("poolRecorder", BeanPostProcessor.class, () -> new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (bean instanceof SourceExecutionPool pool) created.add(pool);
                return bean;
            }
        }).run(context -> assertThat(context).hasFailed());
        assertThat(created).hasSize(2).allMatch(SourceExecutionPool::isShutdown);
    }

    @Test
    void customRuntimeCannotReplaceTheApprovedDriver() {
        enabledWithout(null).withBean(AgentRuntime.class, () -> mock(AgentRuntime.class))
                .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("AGENT_RUNTIME_NOT_SUPPORTED"));
    }

    @Test
    void customRecoveryCannotBypassTheFormalRecoveryContract() {
        enabledWithout(null).withBean(AgentRunRecovery.class, () -> mock(AgentRunRecovery.class))
                .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("AGENT_RECOVERY_NOT_SUPPORTED"));
    }

    @ParameterizedTest
    @MethodSource("frameworkComponents")
    void multipleFrameworkComponentsAreRejectedEvenWithPrimary(Class<?> type) {
        duplicatePort(addPort(enabledWithout(null), type), type).run(context -> assertThat(context).hasFailed()
                .getFailure().hasStackTraceContaining("AGENT_SINGLE_PORT_REQUIRED"));
    }

    @Test
    void enablingAgentAlongsideOrdinaryRagDoesNotReplaceItsPipelineOrRetrievers() {
        enabledWithout(null).withConfiguration(AutoConfigurations.of(RagAutoConfiguration.class))
                .withUserConfiguration(RagAutoConfigurationConditionTest.MockAiServices.class)
                .withPropertyValues("nebula.ai.rag.enabled=true", "nebula.ai.agent.rag-pool.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(AgentRuntime.class).hasSingleBean(RagPipeline.class);
                    assertThat(context.getBeansOfType(Retriever.class)).hasSize(1);
                    assertThat(context.getBean(Retriever.class)).isSameAs(context.getBean(VectorStoreRetriever.class));
                    assertThat(context.getBean(HybridRetrievalEngine.class).getRetrievers())
                            .containsExactly(context.getBean(VectorStoreRetriever.class));
                    assertThat(context.getBeansOfType(SourceExecutionPool.class)).hasSize(3);
                });
    }

    @Test
    void taskResolverMayDependOnTheSharedModelExecutorWithoutACycle() {
        enabledWithout(AgentTaskResolver.class).withUserConfiguration(ResolverWithModelExecutor.class)
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AgentRuntime.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class ResolverWithModelExecutor {
        @Bean
        AgentTaskResolver taskResolver(AgentModelExecutor modelExecutor) {
            assertThat(modelExecutor).isNotNull();
            return mock(AgentTaskResolver.class);
        }
    }

    @Test
    void contextCloseClosesAllOwnedPoolsAndCancelsActiveAndQueuedWork() throws Exception {
        AtomicReference<List<SourceExecutionPool>> pools = new AtomicReference<>();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        FutureTask<Void> active = new FutureTask<>(() -> { running.countDown(); try {
            new CountDownLatch(1).await();
        } finally { released.countDown(); } return null; });
        FutureTask<Void> queued = new FutureTask<>(() -> null);
        enabledWithout(null).withPropertyValues("nebula.ai.agent.rag-pool.enabled=true").run(context -> {
            pools.set(Arrays.asList(context.getBean(MODEL_POOL, SourceExecutionPool.class),
                    context.getBean(SOURCE_POOL, SourceExecutionPool.class), context.getBean(RAG_POOL, SourceExecutionPool.class)));
            pools.get().getFirst().execute(active);
            assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
            pools.get().getFirst().execute(queued);
        });
        assertThat(pools.get()).allMatch(SourceExecutionPool::isShutdown);
        assertThat(released.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(queued.isCancelled()).isTrue();
        assertThat(active.isDone()).isTrue();
    }

    @Test
    void namedExternalPoolBacksOffAndRemainsOwnedByApplication() {
        try (var external = new SourceExecutionPool(1, 0)) {
            enabledWithout(null).withBean(MODEL_POOL, SourceExecutionPool.class, () -> external,
                    definition -> definition.setDestroyMethodName("")).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(MODEL_POOL)).isSameAs(external);
                assertThat(context.getBeansOfType(SourceExecutionPool.class)).hasSize(2);
            });
            assertThat(external.isShutdown()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {SOURCE_POOL, RAG_POOL})
    void sharedModelAndNestedSourcePoolIsRejected(String otherPool) {
        try (var shared = new SourceExecutionPool(1, 1)) {
            enabledWithout(null).withPropertyValues("nebula.ai.agent.rag-pool.enabled=true")
                    .withBean(MODEL_POOL, SourceExecutionPool.class, () -> shared, definition -> definition.setDestroyMethodName(""))
                    .withBean(otherPool, SourceExecutionPool.class, () -> shared, definition -> definition.setDestroyMethodName(""))
                    .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("AGENT_POOLS_MUST_BE_DISTINCT"));
        }
    }

    @Test
    void alreadyClosedExternalPoolIsRejected() {
        var closed = new SourceExecutionPool(1, 1);
        closed.close();
        enabledWithout(null).withBean(MODEL_POOL, SourceExecutionPool.class, () -> closed)
                .run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("AGENT_POOL_ALREADY_CLOSED"));
    }

    @Test
    void autoConfigurationIsRegisteredExactlyOnce() throws Exception {
        String resource = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
        try (var input = AgentAutoConfiguration.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(input).isNotNull();
            assertThat(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
                    .filter(AgentAutoConfiguration.class.getName()::equals)).hasSize(1);
        }
    }
}
