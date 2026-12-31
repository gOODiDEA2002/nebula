package io.nebula.task.execution;

import io.nebula.task.autoconfigure.TaskAutoConfiguration;
import io.nebula.task.core.TaskContext;
import io.nebula.task.core.TaskExecutor;
import io.nebula.task.core.TaskResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@Timeout(15)
class TaskEngineLimitsTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TaskAutoConfiguration.class))
            .withPropertyValues("nebula.task.enabled=true", "nebula.task.xxl-job.enabled=false");

    private static void register(TaskRegistry registry, String name, Consumer<TaskContext> action) {
        registry.registerExecutor(new TaskExecutor() {
            @Override
            public TaskResult execute(TaskContext context) {
                action.accept(context);
                return TaskResult.success(context);
            }

            @Override
            public String getExecutorName() {
                return name;
            }
        });
    }

    private static void waitFor(CountDownLatch gate) {
        try {
            assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void poolFillsQueueBeforeGrowingAndReleasesRejectedTask() {
        runner.withPropertyValues("nebula.task.executor.core-pool-size=1", "nebula.task.executor.max-pool-size=2",
                "nebula.task.executor.queue-capacity=1", "nebula.task.executor.thread-name-prefix=bounded-")
                .run(ctx -> {
                    TaskEngine engine = ctx.getBean(TaskEngine.class);
                    var gate = new CountDownLatch(1);
                    var started = new CountDownLatch(2);
                    var names = new CopyOnWriteArrayList<String>();
                    var threads = new CopyOnWriteArrayList<String>();
                    for (String name : List.of("one", "two", "three", "four")) {
                        register(ctx.getBean(TaskRegistry.class), name, c -> {
                            names.add(name);
                            threads.add(Thread.currentThread().getName());
                            started.countDown();
                            waitFor(gate);
                        });
                    }
                    try {
                        engine.executeAsync("one", Map.of(), 1, 0);
                        engine.executeAsync("two", Map.of(), 2, 0);
                        engine.executeAsync("three", Map.of(), 3, 0);
                        waitFor(started);
                        assertThatThrownBy(() -> engine.executeAsync("four", Map.of(), 4, 0))
                                .isInstanceOf(RejectedExecutionException.class);
                        assertThat(engine.getRunningTaskCount()).isEqualTo(3);
                        assertThat(engine.isTaskRunning("four")).isFalse();
                        assertThat(engine.getTaskLog(4)).isEmpty();
                        assertThat(names).containsExactlyInAnyOrder("one", "three");
                        assertThat(threads).allMatch(t -> t.startsWith("bounded-"));
                    } finally {
                        gate.countDown();
                    }
                    await().until(() -> engine.getRunningTaskCount() == 0);
                    engine.executeAsync("four", Map.of(), 4, 0);
                    engine.shutdown();
                    assertThatThrownBy(() -> engine.executeAsync("one", Map.of(), 5, 0))
                            .isInstanceOf(RejectedExecutionException.class);
                    await().until(() -> engine.getRunningTaskCount() == 0);
                    assertThat(names).containsExactlyInAnyOrder("one", "two", "three", "four");
                });
    }

    @Test
    void directHandoffKeepsActiveLogsAndCompletesInOrder() {
        runner.withPropertyValues("nebula.task.executor.core-pool-size=1", "nebula.task.executor.max-pool-size=1",
                "nebula.task.executor.queue-capacity=0", "nebula.task.log.max-completed=1")
                .run(ctx -> {
                    TaskEngine engine = ctx.getBean(TaskEngine.class);
                    var started = new CountDownLatch(1);
                    var gate = new CountDownLatch(1);
                    TaskRegistry reg = ctx.getBean(TaskRegistry.class);
                    register(reg, "blocked", c -> {
                        c.getLogger().info("active");
                        started.countDown();
                        waitFor(gate);
                    });
                    Thread caller = Thread.currentThread();
                    register(reg, "sync", c -> {
                        assertThat(Thread.currentThread()).isSameAs(caller);
                        c.getLogger().info("new");
                    });
                    try {
                        engine.executeAsync("blocked", Map.of(), 1, 0);
                        waitFor(started);
                        assertThatThrownBy(() -> engine.executeAsync("sync", Map.of(), 2, 0))
                                .isInstanceOf(RejectedExecutionException.class);
                        engine.executeSync("sync", Map.of(), 2, 0);
                        engine.executeSync("sync", Map.of(), 3, 0);
                        assertThat(engine.getTaskLog(1)).contains("active");
                        assertThat(engine.getTaskLog(2)).isEmpty();
                        assertThat(engine.getTaskLogLines(2)).isZero();
                        assertThat(engine.getTaskLog(3)).contains("new");
                        engine.shutdown();
                    } finally {
                        gate.countDown();
                    }
                    await().until(() -> engine.getRunningTaskCount() == 0);
                    assertThat(engine.getTaskLog(1)).contains("active");
                    assertThat(engine.getTaskLog(3)).isEmpty();
                    engine.cleanupLog(1);
                    assertThat(engine.getTaskLogLines(1)).isZero();
                });
    }

    @Test
    void previousOwnerCannotEvictReplacementOrResurrectClearedLog() {
        runner.withPropertyValues("nebula.task.log.max-completed=1").run(ctx -> {
            var engine = ctx.getBean(TaskEngine.class);
            var registry = ctx.getBean(TaskRegistry.class);
            register(registry, "new", c -> c.getLogger().info("replacement"));
            register(registry, "old", c -> {
                engine.executeSync("new", Map.of(), 42, 0);
                engine.executeSync("new", Map.of(), 43, 0);
            });
            engine.executeSync("old", Map.of(), 42, 0);
            assertThat(engine.getTaskLog(42)).isEmpty();
            assertThat(engine.getTaskLog(43)).contains("replacement");
            register(registry, "clear", c -> engine.cleanupLog(44));
            engine.executeSync("clear", Map.of(), 44, 0);
            assertThat(engine.getTaskLog(44)).isEmpty();
            assertThat(engine.getTaskLog(43)).contains("replacement");
        });
    }

    @Test
    void retainsOnlyLast256LogsByDefault() {
        runner.run(ctx -> {
            var engine = ctx.getBean(TaskEngine.class);
            register(ctx.getBean(TaskRegistry.class), "fast", c -> {});
            for (int i = 0; i < 300; i++) engine.executeSync("fast", Map.of(), i, 0);
            for (int i = 0; i < 300; i++) {
                assertThat(engine.getTaskLog(i).isEmpty()).as("log %d", i).isEqualTo(i < 44);
            }
        });
    }

    @Test
    void capsBothLiveAndCompletedTextWithoutSplittingSurrogates() {
        runner.withPropertyValues("nebula.task.log.max-chars=81").run(ctx -> {
            var engine = ctx.getBean(TaskEngine.class);
            register(ctx.getBean(TaskRegistry.class), "large", c -> {
                c.getLogger().info("old");
                c.getLogger().info("𠮷".repeat(1000) + "正文末尾");
                String log = engine.getTaskLog(1);
                assertThat(log).startsWith("…").endsWith("正文末尾" + System.lineSeparator()).doesNotContain("old");
                assertThat(log.length()).isLessThanOrEqualTo(81);
                assertThat(log.codePoints().anyMatch(cp -> cp >= 0xD800 && cp <= 0xDFFF)).isFalse();
            });
            engine.executeSync("large", Map.of(), 1, 0);
            String log = engine.getTaskLog(1);
            assertThat(log.length()).isLessThanOrEqualTo(81);
            assertThat(engine.getTaskLogLines(1)).isEqualTo((int) log.lines().count());
        });
    }

    @Test
    void concurrentReadersSeeBoundedCompleteSnapshots() throws Exception {
        var logger = new DefaultTaskLogger(9, 0, 127);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writes = pool.submit(() -> {
                waitFor(start);
                for (int i = 0; i < 200; i++) logger.info("第 " + i + " 行");
            });
            var reads = pool.submit(() -> {
                start.countDown();
                do {
                    String contents = logger.getLogContent();
                    assertThat(contents.length()).isLessThanOrEqualTo(127);
                    if (!contents.isEmpty()) assertThat(contents).endsWith(System.lineSeparator());
                } while (!writes.isDone());
            });
            writes.get(5, TimeUnit.SECONDS);
            reads.get(5, TimeUnit.SECONDS);
        }
        assertThat(logger.getLogContent()).startsWith("…").contains("第 199 行");
        logger.clear();
        assertThat(logger.getLogContent()).isEmpty();
        assertThat(logger.getLogLines()).isZero();
    }

    @Test
    void zeroCompletedReleasesLogsEvenIfTaskFails() {
        runner.withPropertyValues("nebula.task.log.max-completed=0").run(ctx -> {
            var engine = ctx.getBean(TaskEngine.class);
            register(ctx.getBean(TaskRegistry.class), "throws", c -> {
                assertThat(engine.getTaskLog(7)).isNotEmpty();
                throw new IllegalStateException("expected");
            });
            assertThat(engine.executeSync("throws", Map.of(), 7, 0).isSuccess()).isFalse();
            assertThat(engine.getTaskLog(7)).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"executor.queue-capacity=-1", "executor.max-pool-size=1",
            "executor.keep-alive-seconds=-1", "log.max-completed=-1", "log.max-chars=0"})
    void rejectsInvalidLimitsAtStartup(String setting) {
        runner.withPropertyValues("nebula.task." + setting)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class));
    }
}
