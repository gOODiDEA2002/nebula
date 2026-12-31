package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.nebula.rpc.async.execution.ExecutionStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AsyncRpcStartRecoveryTest {
    interface Service {
        void run();
    }

    private final AsyncExecutionStorage store = mock(AsyncExecutionStorage.class);
    private final List<AsyncRpcExecution> saved = new ArrayList<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private final JsonMapper mapper = JsonMapper.builder().build();

    AsyncRpcStartRecoveryTest() {
        doAnswer(call -> {
            saved.add(call.getArgument(0));
            return null;
        }).when(store).save(any());
    }

    private String submit(AsyncRpcExecutionManager manager) throws Exception {
        return manager.submitAsync(Service.class, Service.class.getMethod("run"), null, calls::incrementAndGet)
                .getExecutionId();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void retriesOnlyStartupRead(int failures) throws Exception {
        when(store.findById(any())).thenAnswer(call -> {
            if (attempts.incrementAndGet() <= failures) throw new IllegalStateException("暂时不可读");
            return saved.getFirst().toBuilder().build();
        });
        try (var manager = new AsyncRpcExecutionManager(store, Runnable::run, mapper)) {
            submit(manager);
        }
        assertThat(attempts).hasValue(failures + 1);
        assertThat(calls).hasValue(1);
        assertThat(saved).extracting(AsyncRpcExecution::getStatus).containsExactly(PENDING, RUNNING, SUCCESS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "down", "changed", "cancelled", "running"})
    void uncertainOrChangedRecordDoesNotStart(String scenario) throws Exception {
        when(store.findById(any())).thenAnswer(call -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("首次读取失败");
            return switch (scenario) {
                case "empty" -> null;
                case "down" -> throw new IllegalStateException("仍不可读");
                case "changed" -> saved.getFirst().toBuilder().executionId("other").build();
                case "cancelled" -> saved.getFirst().toBuilder().status(CANCELLED).build();
                default -> saved.getFirst().toBuilder().status(RUNNING).build();
            };
        });
        try (var manager = new AsyncRpcExecutionManager(store, Runnable::run, mapper)) {
            String id = submit(manager);
            assertThat(calls).hasValue(0);
            assertThat(saved).extracting(AsyncRpcExecution::getStatus).containsExactly(PENDING);
            assertThat(attempts).hasValue(scenario.equals("down") || scenario.equals("empty") ? 3 : 2);
            // 退出后必须按存储中的最新状态取消，不能再以在途快照覆盖其他执行者。
            doReturn(saved.getFirst().toBuilder().status(SUCCESS).build()).when(store).findById(id);
            assertThat(manager.cancel(id)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "interrupt", "close"})
    void canStopWhileWaitingToRecheck(String action) throws Exception {
        var entered = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        when(store.findById(any())).thenAnswer(call -> {
            if (attempts.incrementAndGet() == 1) {
                worker.set(Thread.currentThread());
                entered.countDown();
                throw new IllegalStateException("启动读取失败");
            }
            return saved.getFirst();
        });
        try (var pool = Executors.newSingleThreadExecutor();
             var manager = new AsyncRpcExecutionManager(store, pool, mapper);
             var other = new AsyncRpcExecutionManager(store, Runnable::run, mapper)) {
            var id = submit(manager);
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            switch (action) {
                case "cancel" -> assertThat(other.cancel(id)).isTrue();
                case "interrupt" -> worker.get().interrupt();
                case "close" -> manager.close();
            }
            pool.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertThat(calls).hasValue(0);
            assertThat(attempts).hasValue(1);
            assertThat(saved.getLast().getStatus()).isEqualTo(action.equals("cancel") ? CANCELLED : PENDING);
        }
    }

    @Test
    void unconfirmedStartWriteNeverDispatchesBusiness() throws Exception {
        when(store.findById(any())).thenThrow(new IllegalStateException("首次读取失败"))
                .thenAnswer(call -> saved.getFirst());
        doAnswer(call -> {
            AsyncRpcExecution execution = call.getArgument(0);
            if (execution.getStatus() == RUNNING) {
                attempts.incrementAndGet();
                throw new IllegalStateException("启动写入失败");
            }
            saved.add(execution);
            return null;
        }).when(store).save(any());
        try (var manager = new AsyncRpcExecutionManager(store, Runnable::run, mapper)) {
            submit(manager);
        }
        assertThat(attempts).hasValue(3);
        assertThat(calls).hasValue(0);
        assertThat(saved).extracting(AsyncRpcExecution::getStatus).containsExactly(PENDING);
    }
}
