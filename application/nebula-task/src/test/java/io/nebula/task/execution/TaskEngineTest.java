package io.nebula.task.execution;

import io.nebula.task.core.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * TaskEngine单元测试
 */
@ExtendWith(MockitoExtension.class)
class TaskEngineTest {
    
    @Mock
    private TaskRegistry taskRegistry;
    
    @InjectMocks
    private TaskEngine taskEngine = new TaskEngine();
    
    @AfterEach
    void shutDownPool() {
        taskEngine.shutdown();
    }
    
    @Test
    void testRegistryIndexesSupportedTaskTypesAndName() {
        TaskRegistry registry = new TaskRegistry();
        TaskExecutor executor = new TestTaskExecutor("manual") {
            @Override
            public boolean supports(TaskType type) {
                return type == TaskType.MANUAL;
            }
        };
        registry.registerExecutor(executor);

        assertThat(registry.findExecutor("manual")).isSameAs(executor);
        assertThat(registry.findExecutor(TaskType.MANUAL, "manual")).isSameAs(executor);
        assertThat(registry.findExecutor(TaskType.SCHEDULED, "manual")).isNull();
        assertThat(registry.findExecutor("missing")).isNull();
    }

    /**
     * 测试同步执行任务
     */
    @Test
    void testExecuteSync() {
        String taskName = "test-task";
        TaskExecutor executor = new TestTaskExecutor(taskName);
        Map<String, Object> parameters = new HashMap<>();
        
        when(taskRegistry.findExecutor(taskName)).thenReturn(executor);
        
        TaskResult result = taskEngine.executeSync(taskName, parameters, 1001, System.currentTimeMillis());
        
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTaskName()).isEqualTo(taskName);
    }
    
    /**
     * 测试同步执行任务（找不到执行器）
     */
    @Test
    void testExecuteSyncExecutorNotFound() {
        String taskName = "non-exist-task";
        Map<String, Object> parameters = new HashMap<>();
        
        when(taskRegistry.findExecutor(taskName)).thenReturn(null);
        
        TaskResult result = taskEngine.executeSync(taskName, parameters, 1001, System.currentTimeMillis());
        
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("找不到任务执行器");
    }
    
    @Test
    void testExecuteAsyncTracksRunningTaskUntilCompletion() throws InterruptedException {
        String taskName = "long-running-task";
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TaskExecutor executor = new TestTaskExecutor(taskName) {
            @Override
            public TaskResult execute(TaskContext context) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        return TaskResult.failure(context, "等待释放任务超时");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return TaskResult.failure(context, e);
                }
                return TaskResult.success(context);
            }
        };
        when(taskRegistry.findExecutor(taskName)).thenReturn(executor);

        try {
            taskEngine.executeAsync(taskName, Map.of(), 1001, System.currentTimeMillis());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            verify(taskRegistry).findExecutor(taskName);
            assertThat(taskEngine.isTaskRunning(taskName)).isTrue();
        } finally {
            release.countDown();
        }
        await().until(() -> !taskEngine.isTaskRunning(taskName));
    }

    @Test
    void testSuccessfulCallbacksRunInOrder() {
        TaskExecutor executor = spy(new TestTaskExecutor("callbacks"));
        when(taskRegistry.findExecutor("callbacks")).thenReturn(executor);

        TaskResult result = taskEngine.executeSync("callbacks", Map.of(), 1001, System.currentTimeMillis());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTaskId()).isEqualTo("1001");
        var order = inOrder(executor);
        var context = org.mockito.ArgumentCaptor.forClass(TaskContext.class);
        order.verify(executor).beforeExecute(context.capture());
        order.verify(executor).execute(same(context.getValue()));
        order.verify(executor).afterExecute(same(context.getValue()), same(result));
        verify(executor, never()).handleException(any(), any());
    }

    @Test
    void testExecutionFailureUsesCustomExceptionHandler() {
        RuntimeException failure = new RuntimeException("测试异常");
        TaskExecutor executor = mock(TaskExecutor.class);
        when(taskRegistry.findExecutor("failing")).thenReturn(executor);
        when(executor.execute(any())).thenThrow(failure);
        when(executor.handleException(any(), same(failure)))
                .thenAnswer(call -> TaskResult.failure(call.<TaskContext>getArgument(0), "自定义异常处理"));

        TaskResult result = taskEngine.executeSync("failing", Map.of(), 1001, System.currentTimeMillis());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getException()).isSameAs(failure);
        assertThat(result.getMessage()).isEqualTo("自定义异常处理");
        verify(executor, never()).afterExecute(any(), any());
    }

    /**
     * 测试获取任务日志
     */
    @Test
    void testGetTaskLog() {
        String taskName = "test-task";
        TaskExecutor executor = new TestTaskExecutor(taskName);
        Map<String, Object> parameters = new HashMap<>();
        int logId = 1001;
        
        when(taskRegistry.findExecutor(taskName)).thenReturn(executor);
        
        taskEngine.executeSync(taskName, parameters, logId, System.currentTimeMillis());
        
        String logContent = taskEngine.getTaskLog(logId);
        assertThat(logContent).isNotNull();
        
        int logLines = taskEngine.getTaskLogLines(logId);
        assertThat(logLines).isGreaterThanOrEqualTo(0);
    }
    
    /**
     * 测试任务执行器 - 用于测试
     */
    static class TestTaskExecutor implements TaskExecutor {
        
        private final String executorName;
        
        TestTaskExecutor(String executorName) {
            this.executorName = executorName;
        }
        
        @Override
        public TaskResult execute(TaskContext context) {
            return TaskResult.success(context);
        }

        @Override
        public String getExecutorName() {
            return executorName;
        }
    }
}
