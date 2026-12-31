package io.nebula.rpc.async.execution;

import com.alibaba.nacos.api.NacosFactory;
import io.nebula.rpc.async.annotation.AsyncRpc;
import io.nebula.rpc.async.storage.nacos.NacosAsyncExecutionStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_NACOS_PORT", matches = "[0-9]+")
class NacosExecutionIntegrationTest {

    @Test
    void cancellationAndStartCompeteForTheSamePendingRevision() throws Exception {
        String endpoint = "127.0.0.1:" + System.getenv("NEBULA_TEST_NACOS_PORT");
        String app = "test_" + UUID.randomUUID();
        var mapper = JsonMapper.builder().build();
        var first = NacosFactory.createConfigService(endpoint);
        var second = NacosFactory.createConfigService(endpoint);
        var queued = new AtomicReference<Runnable>();
        var submitter = new AsyncRpcExecutionManager(
                new NacosAsyncExecutionStorage(first, mapper, app), queued::set, mapper);
        var other = new AsyncRpcExecutionManager(
                new NacosAsyncExecutionStorage(second, mapper, app), Runnable::run, mapper);
        var method = String.class.getMethod("trim");
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 12; i++) {
                var calls = new AtomicInteger();
                var e = submitter.submitAsync(String.class, method, new Object[]{"争用"}, calls::incrementAndGet);
                String id = e.getExecutionId();
                try {
                    await().atMost(Duration.ofSeconds(10)).until(() -> other.getExecution(id) != null);
                    boolean cancelled;
                    if (i == 0) {
                        cancelled = other.cancel(id);
                        assertThat(cancelled).isTrue();
                        queued.get().run();
                    } else if (i == 1) {
                        queued.get().run();
                        cancelled = other.cancel(id);
                        assertThat(cancelled).isFalse();
                    } else {
                        var barrier = new CyclicBarrier(2);
                        var run = pool.submit(() -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            queued.get().run();
                            return null;
                        });
                        var cancel = pool.submit(() -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            return other.cancel(id);
                        });
                        cancelled = cancel.get(10, TimeUnit.SECONDS);
                        run.get(10, TimeUnit.SECONDS);
                    }
                    assertThat(calls).hasValue(cancelled ? 0 : 1);
                    ExecutionStatus expected = cancelled ? ExecutionStatus.CANCELLED : ExecutionStatus.SUCCESS;
                    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                        var result = other.getExecution(id);
                        assertThat(result.getStatus()).isEqualTo(expected);
                        assertThat(result.getFinishTime()).isNotNull();
                        if (expected == ExecutionStatus.SUCCESS) {
                            assertThat(result.getResult()).isEqualTo("1");
                            assertThat(result.getStartTime()).isNotNull();
                        }
                    });
                } finally {
                    first.removeConfig("execution_" + id, "ASYNC_RPC_" + app);
                }
            }
        } finally {
            first.shutDown();
            second.shutDown();
        }
    }

    interface TimedService {
        @AsyncRpc(timeout = 1) String slow();
    }

    @Test
    void timeoutSurvivesLateReturnAndStaleConditionalWrite() throws Exception {
        String endpoint = "127.0.0.1:" + System.getenv("NEBULA_TEST_NACOS_PORT");
        String app = "test_" + UUID.randomUUID();
        var mapper = JsonMapper.builder().build();
        var first = NacosFactory.createConfigService(endpoint);
        var second = NacosFactory.createConfigService(endpoint);
        var queued = new AtomicReference<Runnable>();
        var observer = new NacosAsyncExecutionStorage(second, mapper, app);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        try (var manager = new AsyncRpcExecutionManager(
                new NacosAsyncExecutionStorage(first, mapper, app), queued::set, mapper)) {
            String id = manager.submitAsync(TimedService.class, TimedService.class.getMethod("slow"), null, () -> {
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    release.await(20, TimeUnit.SECONDS);
                }
                returned.countDown();
                return "迟到";
            }).getExecutionId();
            try {
                await().atMost(Duration.ofSeconds(10)).until(() -> observer.findSnapshot(id) != null);
                var pending = observer.findSnapshot(id);
                queued.get().run();
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                        assertThat(observer.findById(id).getStatus()).isEqualTo(ExecutionStatus.TIMEOUT));
                var terminal = observer.findSnapshot(id);
                assertThat(terminal.execution().getFinishTime()).isNotNull();
                assertThat(terminal.execution().getMetadata()).containsEntry("failureStage", "timeout");
                assertThat(returned.getCount()).isOne();
                release.countDown();
                assertThat(returned.await(3, TimeUnit.SECONDS)).isTrue();
                var stale = pending.execution().toBuilder().status(ExecutionStatus.SUCCESS).build();
                assertThat(observer.replace(pending, stale)).isNull();
                assertThat(observer.findSnapshot(id)).isEqualTo(terminal);
            } finally {
                release.countDown();
                first.removeConfig("execution_" + id, "ASYNC_RPC_" + app);
            }
        } finally {
            first.shutDown();
            second.shutDown();
        }
    }
}
