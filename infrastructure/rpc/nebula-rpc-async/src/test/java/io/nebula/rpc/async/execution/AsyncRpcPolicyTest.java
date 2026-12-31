package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.annotation.AsyncRpc;
import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.rpc.core.context.RpcContextHolder;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.SocketException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AsyncRpcPolicyTest {
    interface Service {
        @AsyncRpc void plain();
        @AsyncRpc(retry = true) void defaults();
        @AsyncRpc(retry = true, maxRetries = 0) void once();
        @AsyncRpc(retry = true, maxRetries = 2) void retried();
        @AsyncRpc(timeout = 1, retry = true) void timed();
        @AsyncRpc(timeout = -1) void negative();
        @AsyncRpc(timeout = Long.MAX_VALUE) void overflow();
        @AsyncRpc(maxRetries = -1) void invalidRetries();
    }

    private final AsyncExecutionStorage storage = mock(AsyncExecutionStorage.class);
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final ConcurrentHashMap<String, AsyncRpcExecution> records = new ConcurrentHashMap<>();
    private final AsyncRpcExecutionManager manager = new AsyncRpcExecutionManager(storage, Runnable::run, mapper);

    AsyncRpcPolicyTest() {
        doAnswer(invocation -> {
            AsyncRpcExecution e = invocation.getArgument(0);
            records.put(e.getExecutionId(), e);
            return null;
        }).when(storage).save(any());
        when(storage.findById(any())).thenAnswer(invocation -> records.get((String) invocation.getArgument(0)));
    }

    private String submit(AsyncRpcExecutionManager target, String method, Callable<?> call) throws Exception {
        return target.submitAsync(Service.class, Service.class.getMethod(method), null, call).getExecutionId();
    }

    @Test
    void invalidAnnotationsFailBeforePersistenceOrSubmission() {
        for (String method : List.of("negative", "overflow", "invalidRetries")) {
            assertThatThrownBy(() -> submit(manager, method, () -> null)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(records).isEmpty();
    }

    @Test
    void retryCountExcludesFirstAttemptAndZeroTimeoutDoesNotChangeThread() throws Exception {
        var current = Thread.currentThread();
        for (String method : List.of("plain", "once", "retried", "defaults")) {
            var calls = new AtomicInteger();
            int expected = switch (method) {
                case "retried" -> 3;
                case "defaults" -> 4;
                default -> 1;
            };
            String id = submit(manager, method, () -> {
                assertThat(Thread.currentThread()).isSameAs(current);
                assertThat(RpcContextHolder.isSingleAttempt()).isTrue();
                assertThat(RpcContextHolder.remainingNanos()).isEqualTo(Long.MAX_VALUE);
                calls.incrementAndGet();
                throw new RpcNotDispatchedException("没有可用实例", null);
            });
            assertThat(calls).hasValue(expected);
            assertThat(records.get(id).getStatus()).isEqualTo(ExecutionStatus.FAILED);
            assertThat(records.get(id).getMetadata()).containsEntry("attempts", Integer.toString(expected))
                    .containsEntry("stopReason", method.equals("plain") ? "retry-disabled" : "retries-exhausted");
            assertThat(RpcContextHolder.isSingleAttempt()).isFalse();
        }
        assertThat(records).hasSize(4);
    }

    @Test
    void uncertainDeliveryAndBusinessFailuresDoNotRetry() throws Exception {
        for (Exception error : List.of(new SocketException("服务端处理后回包丢失"), new TimeoutException(),
                new SecurityException("鉴权失败"), new IllegalArgumentException("参数或编码错误"),
                new IllegalStateException("UNAVAILABLE: Connection refused"))) {
            var calls = new AtomicInteger();
            String id = submit(manager, "retried", () -> {
                calls.incrementAndGet();
                throw error;
            });
            assertThat(calls).hasValue(1);
            assertThat(records.get(id).getMetadata()).containsEntry("stopReason", "non-retryable");
        }
    }

    @Test
    void interruptedVirtualCallDoesNotInterruptSubmittingThreadOrRetry() throws Exception {
        String id = submit(manager, "timed", () -> {
            throw new InterruptedException("调用线程已被中断");
        });
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        assertThat(records.get(id).getMetadata()).containsEntry("attempts", "1")
                .containsEntry("stopReason", "interrupted");
    }

    @Test
    void timedAttemptsShareOneBudgetAndOneExecutionId() throws Exception {
        var clock = new AtomicLong();
        var calls = new AtomicInteger();
        var target = new AsyncRpcExecutionManager(storage, Runnable::run, mapper, clock::get);
        String id = submit(target, "timed", () -> {
            if (calls.incrementAndGet() == 1) {
                clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(700));
                throw new RpcNotDispatchedException("暂无实例", null);
            }
            return RpcContextHolder.remainingNanos();
        });
        assertThat(records).containsOnlyKeys(id);
        assertThat(records.get(id).getMetadata()).containsEntry("attempts", "2");
        assertThat(records.get(id).getResult()).isEqualTo("300000000");
    }

    @Test
    void startsAfterQueueAndRejectsSuccessAtExactDeadline() throws Exception {
        var clock = new AtomicLong();
        var queued = new AtomicReference<Runnable>();
        var target = new AsyncRpcExecutionManager(storage, queued::set, mapper, clock::get);
        String onTime = submit(target, "timed", () -> RpcContextHolder.remainingNanos());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
        queued.get().run();
        assertThat(records.get(onTime).getResult()).isEqualTo("1000000000");
        String late = submit(target, "timed", () -> clock.addAndGet(TimeUnit.SECONDS.toNanos(1)));
        queued.get().run();
        assertThat(records.get(late).getStatus()).isEqualTo(ExecutionStatus.TIMEOUT);
        assertThat(records.get(late).getResult()).isNull();
    }

    @Test
    void insufficientTimeForBackoffPreservesFailure() throws Exception {
        var clock = new AtomicLong();
        var target = new AsyncRpcExecutionManager(storage, Runnable::run, mapper, clock::get);
        String id = submit(target, "timed", () -> {
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(950));
            throw new RpcNotDispatchedException("未选到实例", null);
        });
        var result = records.get(id);
        assertThat(result.getStatus()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("未选到实例");
        assertThat(result.getMetadata()).containsEntry("attempts", "1")
                .containsEntry("stopReason", "insufficient-time-for-backoff");
    }

    @Test
    void deadlineDuringBackoffPreventsNextAttempt() throws Exception {
        var clock = new AtomicLong();
        var thread = new AtomicReference<Thread>();
        var calls = new AtomicInteger();
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var target = new AsyncRpcExecutionManager(storage, pool, mapper, clock::get);
            String id = submit(target, "timed", () -> {
                calls.incrementAndGet();
                thread.set(Thread.currentThread());
                throw new RpcNotDispatchedException("暂无实例", null);
            });
            await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(1, TimeUnit.MILLISECONDS).until(() ->
                    thread.get() != null && thread.get().getState() == Thread.State.TIMED_WAITING);
            clock.set(TimeUnit.SECONDS.toNanos(1));
            pool.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertThat(calls).hasValue(1);
            assertThat(records.get(id).getStatus()).isEqualTo(ExecutionStatus.TIMEOUT);
        }
    }

    @Test
    void callerRunsTimeoutKeepsSlotUntilIgnoredInterruptActuallyExits() throws Exception {
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var occupied = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        try (var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadPoolExecutor.CallerRunsPolicy());
             var target = new AsyncRpcExecutionManager(storage, pool, mapper)) {
            pool.submit(() -> {
                occupied.countDown();
                return release.await(10, TimeUnit.SECONDS);
            });
            try {
                assertThat(occupied.await(3, TimeUnit.SECONDS)).isTrue();
                String id = submit(target, "timed", () -> {
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        interrupted.countDown();
                        release.await(10, TimeUnit.SECONDS);
                    }
                    finished.countDown();
                    return "迟到";
                });
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
                var result = records.get(id);
                assertThat(result.getStatus()).isEqualTo(ExecutionStatus.TIMEOUT);
                assertThat(result.getFinishTime()).isNotNull();
                assertThat(result.getMetadata()).containsEntry("failureStage", "timeout");
                String denied = submit(target, "timed", () -> "不可执行");
                assertThat(records.get(denied).getMetadata()).containsEntry("attempts", "0")
                        .containsEntry("stopReason", "rejected");
                release.countDown();
                assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(records.get(id)).isSameAs(result);
                assertThat(result.getResult()).isNull();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void closeCancelsRunningCallAndRejectsNewTasks() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var target = new AsyncRpcExecutionManager(storage, pool, mapper);
            String id = submit(target, "timed", () -> {
                entered.countDown();
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw e;
                }
                return "迟到";
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            target.close();
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            pool.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertThat(records.get(id).getMetadata()).containsEntry("stopReason", "interrupted");
            assertThatThrownBy(() -> submit(target, "plain", () -> 1)).isInstanceOf(RejectedExecutionException.class);
            assertThat(records).hasSize(1);
        }
    }
}
