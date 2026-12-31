package io.nebula.autoconfigure.rpc;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.nebula.rpc.async.execution.AsyncRpcExecutionManager;
import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 异步RPC自动配置
 * 
 * @author Nebula Framework
 * @since 2.1.0
 */
@Slf4j
@AutoConfiguration
@EnableConfigurationProperties(AsyncRpcProperties.class)
@ConditionalOnClass(name = "io.nebula.rpc.async.execution.AsyncRpcExecutionManager")
@ConditionalOnProperty(prefix = "nebula.rpc.async", name = "enabled", havingValue = "true", matchIfMissing = false)
@Import(NacosAsyncStorageAutoConfiguration.class)
public class AsyncRpcAutoConfiguration {

    /**
     * 配置异步RPC执行器
     */
    @Bean(name = "asyncRpcExecutor")
    @ConditionalOnMissingBean(name = "asyncRpcExecutor")
    public Executor asyncRpcExecutor(AsyncRpcProperties properties) {
        AsyncRpcProperties.ExecutorConfig config = properties.getExecutor();

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(config.getCorePoolSize());
        executor.setMaxPoolSize(config.getMaxPoolSize());
        executor.setQueueCapacity(config.getQueueCapacity());
        executor.setThreadNamePrefix(config.getThreadNamePrefix());
        // 已接收的任务必须有机会写回终态，关闭时最多等待 30 秒再继续销毁其他组件。
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.setRejectedExecutionHandler((task, pool) -> {
            // 与 CallerRunsPolicy 保持相同的饱和行为，关闭时明确通知提交方。
            if (pool.isShutdown()) {
                throw new RejectedExecutionException("异步 RPC 执行器已关闭");
            }
            task.run();
        });
        executor.initialize();

        log.info("[AsyncRpc] 配置异步执行器: corePoolSize={}, maxPoolSize={}, queueCapacity={}",
                config.getCorePoolSize(), config.getMaxPoolSize(), config.getQueueCapacity());

        return executor;
    }

    /**
     * 配置异步RPC执行管理器
     * 只有当 AsyncExecutionStorage 可用时才创建
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(AsyncExecutionStorage.class)
    public AsyncRpcExecutionManager asyncRpcExecutionManager(
            AsyncExecutionStorage storage,
            Executor asyncRpcExecutor,
            ObjectProvider<ObjectMapper> objectMapperProvider) {

        log.info("[AsyncRpc] 配置执行管理器: storage={}", storage.getClass().getSimpleName());
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        return new AsyncRpcExecutionManager(storage, asyncRpcExecutor, objectMapper);
    }
}
