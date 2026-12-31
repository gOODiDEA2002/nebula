package io.nebula.task.execution;

import io.nebula.task.core.TaskContext;
import io.nebula.task.core.TaskExecutor;
import io.nebula.task.core.TaskResult;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class AsyncTaskAdmissionTest {
    private final TaskEngine engine = new TaskEngine();
    private final ExecutorService pool = mock(ExecutorService.class);
    private final AtomicInteger calls = new AtomicInteger();

    AsyncTaskAdmissionTest() {
        TaskRegistry registry = new TaskRegistry();
        for (String name : new String[]{"a", "b"}) {
            registry.registerExecutor(new TaskExecutor() {
                public String getExecutorName() {
                    return name;
                }

                public TaskResult execute(TaskContext context) {
                    calls.incrementAndGet();
                    if ("b".equals(name)) {
                        throw new IllegalStateException("执行失败");
                    }
                    return TaskResult.success(context);
                }
            });
        }
        ReflectionTestUtils.setField(engine, "taskRegistry", registry);
        ReflectionTestUtils.setField(engine, "threadPool", pool);
    }

    @Test
    void reserveBeforeSubmissionAndReleaseAfterCompletion() throws Exception {
        // 暂不启动工作线程，稳定覆盖检查任务名到开始执行之间的窗口。
        Queue<Runnable> queued = new ConcurrentLinkedQueue<>();
        doAnswer(call -> queued.add(call.getArgument(0))).when(pool).execute(any());
        CyclicBarrier gate = new CyclicBarrier(16);
        try (var senders = Executors.newFixedThreadPool(16)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 16; i++) {
                int id = i;
                futures.add(senders.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    engine.executeAsync("a", Map.of(), id, 0);
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(queued).hasSize(1);
        assertThat(engine.getRunningTaskCount()).isOne();
        engine.executeAsync("b", Map.of(), 17, 0);
        assertThat(engine.getRunningTaskCount()).isEqualTo(2);
        queued.remove().run();
        assertThat(calls.get()).isOne();
        assertThat(engine.isTaskRunning("a")).isFalse();
        queued.remove().run();
        assertThat(engine.getRunningTaskCount()).isZero();
        engine.executeAsync("a", Map.of(), 18, 0);
        queued.remove().run();
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void rejectionAllowsNextSubmission() {
        doThrow(RejectedExecutionException.class).doNothing().when(pool).execute(any());
        assertThatThrownBy(() -> engine.executeAsync("a", Map.of(), 1, 0))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(engine.isTaskRunning("a")).isFalse();
        engine.executeAsync("a", Map.of(), 2, 0);
        assertThat(engine.isTaskRunning("a")).isTrue();
    }
}
