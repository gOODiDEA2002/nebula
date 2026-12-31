package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.annotation.AsyncRpc;
import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import io.nebula.rpc.async.storage.ConditionalAsyncExecutionStorage;
import io.nebula.rpc.async.storage.ConditionalAsyncExecutionStorage.Snapshot;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AsyncRpcExecutionManagerTest {

    @Test
    void executionStartsWhenSavedRecordIsNotImmediatelyVisible() throws Exception {
        AsyncExecutionStorage storage = mock(AsyncExecutionStorage.class);
        AtomicReference<Runnable> queuedTask = new AtomicReference<>();
        AtomicBoolean callableInvoked = new AtomicBoolean();
        when(storage.findById(any())).thenReturn(null);
        List<AsyncRpcExecution> writes = new ArrayList<>();
        JsonMapper mapper = JsonMapper.builder().build();
        doAnswer(invocation -> {
            byte[] bytes = mapper.writeValueAsBytes((Object) invocation.getArgument(0));
            writes.add(mapper.readValue(bytes, AsyncRpcExecution.class));
            return null;
        }).when(storage).save(any());

        AsyncRpcExecutionManager manager = new AsyncRpcExecutionManager(
                storage, queuedTask::set, JsonMapper.builder().build());
        Method method = TestService.class.getMethod("execute", String.class);

        manager.submitAsync(TestService.class, method, new Object[]{"input"}, () -> {
            callableInvoked.set(true);
            return "result";
        });
        queuedTask.get().run();

        assertThat(callableInvoked).isTrue();
        assertThat(writes).extracting(AsyncRpcExecution::getStatus)
                .containsExactly(ExecutionStatus.PENDING, ExecutionStatus.RUNNING, ExecutionStatus.SUCCESS);
        assertThat(writes.getLast().getResult()).isEqualTo("\"result\"");
        assertThat(writes.getLast().getStartTime()).isNotNull();
        assertThat(writes.getLast().getFinishTime()).isAfterOrEqualTo(writes.getLast().getStartTime());
    }

    @Test
    void cancelledQueuedExecutionDoesNotInvokeCallable() throws Exception {
        AsyncExecutionStorage storage = mock(AsyncExecutionStorage.class);
        AtomicReference<AsyncRpcExecution> storedExecution = new AtomicReference<>();
        AtomicReference<Runnable> queuedTask = new AtomicReference<>();

        doAnswer(invocation -> {
            storedExecution.set(invocation.getArgument(0));
            return null;
        }).when(storage).save(any(AsyncRpcExecution.class));
        when(storage.findById(any())).thenAnswer(invocation -> storedExecution.get());
        doAnswer(invocation -> {
            storedExecution.get().setStatus(invocation.getArgument(1));
            return null;
        }).when(storage).updateStatus(any(), any(ExecutionStatus.class));

        AsyncRpcExecutionManager manager = new AsyncRpcExecutionManager(
                storage, queuedTask::set, JsonMapper.builder().build());
        AtomicBoolean callableInvoked = new AtomicBoolean();
        Callable<String> callable = () -> {
            callableInvoked.set(true);
            return "result";
        };
        Method method = TestService.class.getMethod("execute", String.class);

        AsyncRpcExecution execution = manager.submitAsync(
                TestService.class, method, new Object[]{"input"}, callable);

        assertThat(manager.cancel(execution.getExecutionId())).isTrue();
        assertThat(storedExecution.get().getStatus()).isEqualTo(ExecutionStatus.CANCELLED);

        queuedTask.get().run();

        assertThat(storedExecution.get().getStatus()).isEqualTo(ExecutionStatus.CANCELLED);
        assertThat(callableInvoked).isFalse();
        verify(storage, org.mockito.Mockito.never())
                .updateStatus(execution.getExecutionId(), ExecutionStatus.RUNNING);
    }

    @Test
    void terminalWriteRetriesNeverInvokeBusinessTwice() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var attempts = new AtomicInteger();
        var calls = new AtomicInteger();
        var writes = new ArrayList<AsyncRpcExecution>();
        doAnswer(invocation -> {
            AsyncRpcExecution e = invocation.getArgument(0);
            writes.add(e);
            if (e.getStatus() == ExecutionStatus.SUCCESS && attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("暂时无法保存");
            }
            return null;
        }).when(storage).save(any());
        var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build());
        var pending = manager.submitAsync(TestService.class, TestService.class.getMethod("retried"),
                null, calls::incrementAndGet);
        assertThat(calls).hasValue(1);
        assertThat(attempts).hasValue(2);
        assertThat(writes).extracting(AsyncRpcExecution::getStatus).containsExactly(
                ExecutionStatus.PENDING, ExecutionStatus.RUNNING, ExecutionStatus.SUCCESS, ExecutionStatus.SUCCESS);
        assertThat(writes.get(2)).isEqualTo(writes.get(3));
        assertThat(pending.getStatus()).isEqualTo(ExecutionStatus.PENDING);
    }

    @Test
    void unavailableStorageStopsAfterTwoRetriesWithoutReportingBusinessFailure() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var calls = new AtomicInteger();
        List<ExecutionStatus> writes = new ArrayList<>();
        doAnswer(invocation -> {
            AsyncRpcExecution e = invocation.getArgument(0);
            writes.add(e.getStatus());
            if (e.getStatus() == ExecutionStatus.SUCCESS) {
                throw new IllegalStateException("写入失败");
            }
            return null;
        }).when(storage).save(any());
        new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build())
                .submitAsync(TestService.class, method(), null, calls::incrementAndGet);
        assertThat(calls).hasValue(1);
        assertThat(writes).containsExactly(ExecutionStatus.PENDING, ExecutionStatus.RUNNING,
                ExecutionStatus.SUCCESS, ExecutionStatus.SUCCESS, ExecutionStatus.SUCCESS);
    }

    @Test
    void rejectedSubmissionIsTerminalAndInitialSaveFailureDoesNotDispatch() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        AtomicReference<AsyncRpcExecution> last = new AtomicReference<>();
        var dispatches = new AtomicInteger();
        doAnswer(invocation -> {
            last.set(invocation.getArgument(0));
            return null;
        }).when(storage).save(any());
        var manager = new AsyncRpcExecutionManager(storage, task -> {
            dispatches.incrementAndGet();
            throw new RejectedExecutionException("closed");
        }, JsonMapper.builder().build());
        assertThatThrownBy(() -> manager.submitAsync(TestService.class, method(), null, () -> "never"))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(last.get().getFinishTime()).isNotNull();
        assertThat(last.get().getMetadata()).containsEntry("attempts", "0").containsEntry("stopReason", "rejected");
        org.mockito.Mockito.doThrow(new IllegalStateException("down")).when(storage).save(any());
        assertThatThrownBy(() -> manager.submitAsync(TestService.class, method(), null, () -> "never"))
                .hasMessage("down");
        assertThat(dispatches).hasValue(1);
    }

    @Test
    void conditionalCreationMustBeAcknowledgedBeforeDispatch() {
        var storage = mock(ConditionalAsyncExecutionStorage.class);
        var dispatched = new AtomicInteger();
        var manager = new AsyncRpcExecutionManager(storage, task -> dispatched.incrementAndGet(),
                JsonMapper.builder().build());
        assertThatThrownBy(() -> manager.submitAsync(TestService.class, method(), null, () -> "never"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("未确认");
        assertThat(dispatched).hasValue(0);
    }

    @Test
    void unconfirmedStartCannotInvokeBusinessOrFallBackToUnconditionalSave() throws Exception {
        var storage = mock(ConditionalAsyncExecutionStorage.class);
        var pending = new AtomicReference<Snapshot>();
        when(storage.create(any())).thenAnswer(invocation -> {
            pending.set(new Snapshot(invocation.getArgument(0), "version"));
            return pending.get();
        });
        var calls = new AtomicInteger();
        var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build());
        manager.submitAsync(TestService.class, method(), null, calls::incrementAndGet);
        assertThat(calls).hasValue(0);
        verify(storage, org.mockito.Mockito.times(3)).replace(org.mockito.ArgumentMatchers.eq(pending.get()), any());
        verify(storage, org.mockito.Mockito.never()).save(any());
    }

    @Test
    void resultEncodingAndBusinessErrorsAreDistinguishable() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        AtomicReference<AsyncRpcExecution> last = new AtomicReference<>();
        doAnswer(invocation -> {
            last.set(invocation.getArgument(0));
            return null;
        }).when(storage).save(any());
        var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build());
        manager.submitAsync(TestService.class, method(), null, () -> {
            throw new IllegalArgumentException("业务错误");
        });
        assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(last.get().getErrorMessage()).isEqualTo("业务错误");
        assertThat(last.get().getMetadata()).doesNotContainKey("businessCompleted");
        manager.submitAsync(TestService.class, method(), null, BrokenResult::new);
        assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(last.get().getMetadata()).containsEntry("businessCompleted", "true")
                .containsEntry("failureStage", "result-encoding");
    }

    @Test
    void acknowledgedByReadAfterLostResponse() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var committed = new AtomicReference<AsyncRpcExecution>();
        var writes = new AtomicInteger();
        var calls = new AtomicInteger();
        var mapper = JsonMapper.builder().build();
        when(storage.findById(any())).thenAnswer(i -> committed.get());
        doAnswer(invocation -> {
            AsyncRpcExecution e = invocation.getArgument(0);
            committed.set(mapper.readValue(mapper.writeValueAsBytes(e), AsyncRpcExecution.class));
            writes.incrementAndGet();
            if (e.getStatus() != ExecutionStatus.PENDING) {
                throw new IllegalStateException("写入响应丢失");
            }
            return null;
        }).when(storage).save(any());
        var manager = new AsyncRpcExecutionManager(storage, Runnable::run, mapper);
        manager.submitAsync(TestService.class, method(), null, calls::incrementAndGet);
        assertThat(calls).hasValue(1);
        assertThat(writes).hasValue(3);
        assertThat(committed.get().getStatus()).isEqualTo(ExecutionStatus.SUCCESS);
    }

    @Test
    void callerMutationAndInvisibleCancellationCannotReviveTask() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var queued = new AtomicReference<Runnable>();
        var calls = new AtomicInteger();
        var manager = new AsyncRpcExecutionManager(storage, queued::set, JsonMapper.builder().build());
        var e = manager.submitAsync(TestService.class, method(), null, calls::incrementAndGet);
        String id = e.getExecutionId();
        e.setExecutionId("changed");
        assertThat(manager.cancel(id)).isTrue();
        assertThat(manager.cancel(id)).isFalse();
        queued.get().run();
        assertThat(calls).hasValue(0);
    }

    @Test
    void managersSharingLegacyStorageSerializeCancelAndStartEvenWhenReadsLag() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var queued = new AtomicReference<Runnable>();
        var mapper = JsonMapper.builder().build();
        var submitter = new AsyncRpcExecutionManager(storage, queued::set, mapper);
        var other = new AsyncRpcExecutionManager(storage, Runnable::run, mapper);
        var calls = new AtomicInteger();
        var pending = submitter.submitAsync(TestService.class, method(), null, calls::incrementAndGet);
        assertThat(other.cancel(pending.getExecutionId())).isTrue();
        queued.get().run();
        assertThat(calls).hasValue(0);

        var current = new AtomicReference<AsyncRpcExecution>();
        var cancelled = new AtomicBoolean();
        current.set(submitter.submitAsync(TestService.class, method(), null, () -> {
            cancelled.set(other.cancel(current.get().getExecutionId()));
            return calls.incrementAndGet();
        }));
        when(storage.findById(current.get().getExecutionId())).thenReturn(current.get());
        queued.get().run();
        assertThat(cancelled).isFalse();
        assertThat(calls).hasValue(1);
    }

    @Test
    void errorsAreRecordedAndPropagatedWithAndWithoutDeadline() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var last = new AtomicReference<AsyncRpcExecution>();
        doAnswer(invocation -> {
            last.set(invocation.getArgument(0));
            return null;
        }).when(storage).save(any());
        var calls = new AtomicInteger();
        var error = new AssertionError("业务断言");
        try (var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build())) {
            for (Method m : List.of(method(), TestService.class.getMethod("retried"))) {
                assertThatThrownBy(() -> manager.submitAsync(TestService.class, m, null, () -> {
                    calls.incrementAndGet();
                    throw error;
                })).isSameAs(error);
                assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.FAILED);
                assertThat(last.get().getFinishTime()).isNotNull();
                assertThat(last.get().getMetadata()).containsEntry("failureStage", "business")
                        .containsEntry("attempts", "1");
                assertThat(last.get().getErrorStack()).contains("AssertionError");
            }
            assertThat(calls).hasValue(2);
            manager.submitAsync(TestService.class, method(), null, () -> "ok");
            assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.SUCCESS);
        }
    }

    @Test
    void resultEncodingErrorPreservesBusinessCompletion() {
        var storage = mock(AsyncExecutionStorage.class);
        var last = new AtomicReference<AsyncRpcExecution>();
        doAnswer(invocation -> {
            last.set(invocation.getArgument(0));
            return null;
        }).when(storage).save(any());
        var mapper = mock(tools.jackson.databind.ObjectMapper.class);
        var error = new AssertionError("结果编码断言");
        when(mapper.writeValueAsString("result")).thenThrow(error);
        try (var manager = new AsyncRpcExecutionManager(storage, Runnable::run, mapper)) {
            assertThatThrownBy(() -> manager.submitAsync(TestService.class, method(), null, () -> "result"))
                    .isSameAs(error);
            assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.FAILED);
            assertThat(last.get().getMetadata()).containsEntry("businessCompleted", "true")
                    .containsEntry("failureStage", "result-encoding");
        }
    }

    static class BrokenResult {
        public String getValue() {
            throw new IllegalStateException("编码失败");
        }
    }

    private static Method method() throws NoSuchMethodException {
        return TestService.class.getMethod("execute", String.class);
    }

    interface TestService {
        String execute(String input);
        @AsyncRpc(retry = true, timeout = 1) int retried();
    }

    @Test
    void cancelRejectsWrongIdentityWithoutWritingEitherRecord() {
        var other = AsyncRpcExecution.builder().executionId("B").status(ExecutionStatus.PENDING).build();
        var legacy = mock(AsyncExecutionStorage.class);
        when(legacy.findById("A")).thenReturn(other);
        var versioned = mock(ConditionalAsyncExecutionStorage.class);
        when(versioned.findSnapshot("A")).thenReturn(new Snapshot(other, "v1"), new Snapshot(null, "v2"));
        for (var storage : List.of(legacy, versioned)) {
            try (var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build())) {
                assertThat(manager.cancel("A")).isFalse();
                assertThat(manager.cancel("A")).isFalse();
                assertThat(manager.cancel(" ")).isFalse();
                assertThat(manager.cancel(null)).isFalse();
                verify(storage, org.mockito.Mockito.never()).save(any());
            }
        }
        verify(versioned, org.mockito.Mockito.never()).replace(any(), any());
        assertThat(other.getStatus()).isEqualTo(ExecutionStatus.PENDING);
    }

    @Test
    void cancelStopsWhenReadBackReturnsAnotherExecution() {
        var storage = mock(ConditionalAsyncExecutionStorage.class);
        var a = AsyncRpcExecution.builder().executionId("A").status(ExecutionStatus.PENDING).build();
        when(storage.findSnapshot("A")).thenReturn(new Snapshot(a, "1"),
                new Snapshot(a.toBuilder().executionId("B").build(), "2"));
        try (var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build())) {
            assertThat(manager.cancel("A")).isFalse();
        }
        verify(storage).replace(any(), any());
    }

    @Test
    void invalidCreationNeverDispatchesEvenWhenStorageMutatesInput() throws Exception {
        for (String mode : List.of("empty", "id", "args", "status", "version", "metadata", "throw")) {
            var store = mock(ConditionalAsyncExecutionStorage.class);
            when(store.create(any())).thenAnswer(i -> {
                AsyncRpcExecution value = i.getArgument(0);
                switch (mode) {
                    case "empty" -> { return new Snapshot(null, "1"); }
                    case "id" -> value.setExecutionId("other");
                    case "args" -> value.setArguments("different");
                    case "status" -> value.setStatus(ExecutionStatus.RUNNING);
                    case "version" -> { return new Snapshot(value, " "); }
                    case "metadata" -> value.getMetadata().put("changed", "true");
                    default -> throw new IllegalStateException("lost");
                }
                return new Snapshot(value, "1");
            });
            try (var manager = new AsyncRpcExecutionManager(store, task -> {
                throw new AssertionError("unexpected dispatch " + mode);
            }, JsonMapper.builder().build())) {
                assertThatThrownBy(() -> manager.submitAsync(TestService.class, method(), null, () -> "never"))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("stage=create");
                verify(store, org.mockito.Mockito.never()).replace(any(), any());
            }
        }
    }

    @Test
    void oldPendingReceiptCannotConfirmCancellationOrStart() throws Exception {
        var store = mock(ConditionalAsyncExecutionStorage.class);
        var queue = new AtomicReference<Runnable>();
        when(store.create(any())).thenAnswer(i -> new Snapshot(i.getArgument(0), "1"));
        when(store.replace(any(), any())).thenAnswer(i -> i.getArgument(0));
        var calls = new AtomicInteger();
        try (var manager = new AsyncRpcExecutionManager(store, queue::set, JsonMapper.builder().build())) {
            var task = manager.submitAsync(TestService.class, method(), null, calls::incrementAndGet);
            assertThat(manager.cancel(task.getExecutionId())).isFalse();
            queue.get().run();
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void lostRunningResponseAndWrongResultRequireExactReadbackWithoutReplayingBusiness() throws Exception {
        var store = mock(ConditionalAsyncExecutionStorage.class);
        var stored = new AtomicReference<Snapshot>();
        when(store.create(any())).thenAnswer(i -> new Snapshot(i.getArgument(0), "1"));
        when(store.replace(any(), any())).thenAnswer(i -> {
            AsyncRpcExecution next = i.getArgument(1);
            if (next.getStatus() == ExecutionStatus.RUNNING) {
                stored.set(new Snapshot(next, "2"));
                throw new IllegalStateException("lost");
            }
            next.setResult("wrong");
            stored.set(new Snapshot(next, "3"));
            return stored.get();
        });
        when(store.findSnapshot(any())).thenAnswer(i -> stored.get());
        var calls = new AtomicInteger();
        try (var manager = new AsyncRpcExecutionManager(store, Runnable::run, JsonMapper.builder().build())) {
            var task = manager.submitAsync(TestService.class, method(), null, calls::incrementAndGet);
            verify(store, org.mockito.Mockito.times(2)).findSnapshot(task.getExecutionId());
            assertThat(calls).hasValue(1);
        }
    }
}
