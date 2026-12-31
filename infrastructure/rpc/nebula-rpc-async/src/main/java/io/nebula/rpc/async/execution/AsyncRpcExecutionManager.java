package io.nebula.rpc.async.execution;

import tools.jackson.databind.ObjectMapper;
import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import io.nebula.rpc.async.storage.ConditionalAsyncExecutionStorage;
import io.nebula.rpc.async.storage.ConditionalAsyncExecutionStorage.Snapshot;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;

/**
 * 异步RPC执行管理器
 * 
 * <p>负责提交异步执行、管理执行状态、查询执行结果
 * 
 * @author Nebula Framework
 * @since 2.1.0
 */
@Slf4j
public class AsyncRpcExecutionManager implements AutoCloseable {
    
    private final AsyncExecutionStorage storage;
    private final Executor rpcExecutor;
    private final TimedRpcCalls timedCalls;
    private final LongSupplier nanoTime;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Submission> active;
    private static final int[] RETRY_DELAYS_MS = {100, 500};

    // 旧存储不支持条件写入，同一存储的管理器共享在途任务。弱键避免阻止应用上下文释放。
    private static final Map<AsyncExecutionStorage, ConcurrentHashMap<String, Submission>> LEGACY_TASKS =
            new WeakHashMap<>();

    public AsyncRpcExecutionManager(AsyncExecutionStorage storage, Executor rpcExecutor, ObjectMapper objectMapper) {
        this(storage, rpcExecutor, objectMapper, System::nanoTime);
    }

    AsyncRpcExecutionManager(AsyncExecutionStorage storage, Executor rpcExecutor, ObjectMapper objectMapper,
                             LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.storage = storage;
        this.rpcExecutor = rpcExecutor;
        this.timedCalls = new TimedRpcCalls(rpcExecutor);
        this.objectMapper = objectMapper;
        if (storage instanceof ConditionalAsyncExecutionStorage) {
            active = new ConcurrentHashMap<>();
        } else {
            synchronized (LEGACY_TASKS) {
                active = LEGACY_TASKS.computeIfAbsent(storage, key -> new ConcurrentHashMap<>());
            }
        }
    }

    // 提交方只能拿到副本。启动与取消共用监视器，业务执行不持锁。
    private static final class Submission {
        private final String id;
        private Snapshot current;

        Submission(Snapshot initial) {
            this.id = initial.execution().getExecutionId();
            this.current = initial;
        }
    }
    
    /**
     * 提交异步执行
     *
     * @param interfaceClass RPC接口类
     * @param method 方法
     * @param args 参数
     * @param callable 实际执行逻辑
     * @param <T> 返回类型
     * @return 执行记录
     */
    public <T> AsyncRpcExecution submitAsync(
            Class<?> interfaceClass,
            Method method,
            Object[] args,
            Callable<T> callable) {
        
        timedCalls.checkOpen();
        var invocation = new AsyncRpcInvocation<>(method, callable, nanoTime);
        AsyncRpcExecution pending = createExecution(interfaceClass, method, args);
        String id = pending.getExecutionId();
        Snapshot initial;
        if (storage instanceof ConditionalAsyncExecutionStorage conditional) {
            Snapshot saved;
            try {
                saved = conditional.create(copy(pending));
            } catch (RuntimeException e) {
                throw new IllegalStateException("异步执行首次保存未确认，stage=create, requested=" + id, e);
            }
            if (!versioned(saved) || !pending.equals(saved.execution())) {
                String actual = saved == null || saved.execution() == null ? null : saved.execution().getExecutionId();
                throw new IllegalStateException("异步执行首次保存未确认，stage=create, requested=" + id + ", actual=" + actual);
            }
            initial = new Snapshot(pending, saved.version());
        } else {
            storage.save(copy(pending));
            initial = new Snapshot(pending, null);
        }
        Submission task = new Submission(initial);
        active.put(id, task);
        try {
            rpcExecutor.execute(() -> {
                try {
                    executeAsync(task, invocation);
                } finally {
                    active.remove(id, task);
                }
            });
        } catch (RejectedExecutionException e) {
            try {
                synchronized (task) {
                    if (task.current == initial) {
                        var rejected = invocation.terminal(pending, "rejected");
                        task.current = write(initial, failure(rejected, e, "submission"));
                    }
                }
            } finally {
                active.remove(id, task);
            }
            throw e;
        } catch (RuntimeException e) {
            active.remove(id, task);
            log.error("[AsyncRpc] 提交结果未知: executionId={}", id, e);
            throw e;
        }
        return copy(pending);
    }

    private <T> void executeAsync(Submission task, AsyncRpcInvocation<T> invocation) {
        Snapshot running = start(task);
        if (running == null) {
            return;
        }
        invocation.start();
        T result;
        try {
            timedCalls.checkOpen();
            result = invocation.timed() ? timedCalls.invoke(invocation) : invocation.call();
            invocation.checkDeadline();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Exception | Error e) {
            boolean expired = invocation.remainingNanos() <= 0;
            String reason = expired ? "timeout" : switch (e) {
                case RejectedExecutionException rejected -> "rejected";
                case CancellationException cancelled -> "interrupted";
                case InterruptedException interrupted -> "interrupted";
                default -> null;
            };
            var execution = invocation.terminal(running.execution(), reason);
            var failed = failure(execution, e, expired ? "timeout" : "business");
            if (expired) {
                failed.setStatus(ExecutionStatus.TIMEOUT);
                failed.setErrorMessage("异步 RPC 执行超时");
            }
            log.error("[AsyncRpc] 业务执行失败: executionId={}, status={}", execution.getExecutionId(), failed.getStatus(), e);
            writeTerminal(running, failed, e);
            if (e instanceof InterruptedException && !invocation.timed()) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        AsyncRpcExecution execution = invocation.terminal(running.execution(), "success");
        AsyncRpcExecution terminal;
        try {
            terminal = execution.toBuilder().result(objectMapper.writeValueAsString(result))
                    .finishTime(LocalDateTime.now()).status(ExecutionStatus.SUCCESS).build();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Exception | Error e) {
            terminal = failure(execution, e, "result-encoding");
            terminal.getMetadata().put("businessCompleted", "true");
            terminal.getMetadata().put("stopReason", "result-encoding");
            writeTerminal(running, terminal, e);
            return;
        }
        if (write(running, terminal) != null) {
            log.info("[AsyncRpc] 已保存终态: executionId={}, status={}", execution.getExecutionId(), terminal.getStatus());
        }
    }

    // 先按原快照记录终态，再将 Error 交还执行器。存储失败不能替换业务错误。
    private void writeTerminal(Snapshot running, AsyncRpcExecution terminal, Throwable cause) {
        if (!(cause instanceof Error error)) {
            write(running, terminal);
            return;
        }
        try {
            write(running, terminal);
        } catch (RuntimeException | Error storageFailure) {
            if (storageFailure != error) {
                error.addSuppressed(storageFailure);
            }
        }
        throw error;
    }

    private Snapshot start(Submission task) {
        String id;
        RuntimeException firstFailure = null;
        int reads = 0;
        while (true) {
            synchronized (task) {
                Snapshot pending = task.current;
                if (pending == null || !sameExecution(task.id, pending, "start")
                        || pending.execution().getStatus() != ExecutionStatus.PENDING) {
                    return null;
                }
                if (storage instanceof ConditionalAsyncExecutionStorage) {
                    return markRunning(task, pending);
                }
                id = pending.execution().getExecutionId();
                if (reads > 0 && startupStopped()) {
                    break;
                }
                AsyncRpcExecution found = null;
                reads++;
                try {
                    found = storage.findById(id);
                } catch (RuntimeException e) {
                    if (firstFailure == null) {
                        firstFailure = e;
                    }
                }
                if (found != null) {
                    if (!id.equals(found.getExecutionId()) || found.getStatus() == null) {
                        log.error("[AsyncRpc] 启动读取记录不匹配: executionId={}, stage=start-read, reads={}", id, reads, firstFailure);
                        return null;
                    }
                    if (found.getStatus() != ExecutionStatus.PENDING) {
                        return null;
                    }
                }
                // 仅首次正常读空时允许沿用已保存的快照。出现异常后必须重新确认待执行状态。
                if (firstFailure == null || (found != null && !startupStopped())) {
                    return markRunning(task, pending);
                }
            }
            // 退避时释放任务锁，允许同一存储的其他管理器取消任务。
            if (reads > RETRY_DELAYS_MS.length || startupStopped() || !pauseBeforeRetry(reads - 1)) {
                break;
            }
        }
        log.error("[AsyncRpc] 启动状态待核对: executionId={}, stage=start-read, reads={}", id, reads, firstFailure);
        return null;
    }

    private boolean startupStopped() {
        return timedCalls.isClosed() || Thread.currentThread().isInterrupted();
    }

    private Snapshot markRunning(Submission task, Snapshot pending) {
        AsyncRpcExecution running = pending.execution().toBuilder()
                .status(ExecutionStatus.RUNNING).startTime(LocalDateTime.now()).build();
        task.current = write(pending, running);
        return task.current;
    }

    private static boolean pauseBeforeRetry(int retry) {
        try {
            Thread.sleep(RETRY_DELAYS_MS[retry]);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private AsyncRpcExecution failure(AsyncRpcExecution execution, Throwable e, String stage) {
        var metadata = new HashMap<>(execution.getMetadata());
        metadata.put("failureStage", stage);
        return execution.toBuilder().status(ExecutionStatus.FAILED).finishTime(LocalDateTime.now())
                .errorMessage(e.getMessage()).errorStack(getStackTrace(e)).metadata(metadata).build();
    }

    private Snapshot read(String id) {
        if (storage instanceof ConditionalAsyncExecutionStorage conditional) {
            return conditional.findSnapshot(id);
        }
        AsyncRpcExecution found = storage.findById(id);
        return found == null ? null : new Snapshot(found, null);
    }

    private static AsyncRpcExecution copy(AsyncRpcExecution value) {
        return value.toBuilder().metadata(value.getMetadata() == null ? null : new HashMap<>(value.getMetadata())).build();
    }

    private static boolean versioned(Snapshot value) {
        return value != null && value.version() != null && !value.version().isBlank();
    }

    // 同一版本仍允许旧快照覆盖新状态，不能据此确认状态迁移。
    private static boolean confirmed(Snapshot expected, AsyncRpcExecution target, Snapshot saved) {
        return versioned(saved) && !saved.version().equals(expected.version()) && target.equals(saved.execution());
    }

    /** 只补写原快照。写入响应丢失时先核对内容，绝不退回到业务执行。 */
    private Snapshot write(Snapshot expected, AsyncRpcExecution update) {
        String id = update.getExecutionId();
        RuntimeException failure = null;
        for (int attempt = 0; attempt <= RETRY_DELAYS_MS.length; attempt++) {
            try {
                if (storage instanceof ConditionalAsyncExecutionStorage conditional) {
                    if (!versioned(expected)) return null;
                    Snapshot saved = conditional.replace(
                            new Snapshot(copy(expected.execution()), expected.version()), copy(update));
                    if (saved != null) {
                        if (saved.execution() != null && !sameExecution(id, saved, "write-response")) return null;
                        if (confirmed(expected, update, saved)) return new Snapshot(update, saved.version());
                    }
                } else {
                    storage.save(copy(update));
                    return new Snapshot(update, null);
                }
            } catch (RuntimeException e) {
                failure = e;
            }
            try {
                Snapshot actual = read(id);
                if (actual != null && !sameExecution(id, actual, "write-readback")) return null;
                if (storage instanceof ConditionalAsyncExecutionStorage
                        ? confirmed(expected, update, actual)
                        : actual != null && actual.execution().equals(update)) {
                    return new Snapshot(update, actual.version());
                }
                if (actual != null && !actual.equals(expected)) {
                    log.warn("[AsyncRpc] 放弃覆盖已变化的记录: executionId={}, actual={}, target={}",
                            id, actual.execution().getStatus(), update.getStatus());
                    return null;
                }
            } catch (RuntimeException e) {
                failure = e;
            }
            if (attempt < RETRY_DELAYS_MS.length && !pauseBeforeRetry(attempt)) {
                break;
            }
        }
        String stage = update.getMetadata() == null ? "state-write"
                : update.getMetadata().getOrDefault("failureStage", "state-write");
        log.error("[AsyncRpc] 无法确认状态写入: executionId={}, target={}, stage={}",
                id, update.getStatus(), stage, failure);
        return null;
    }

    private String getStackTrace(Throwable error) {
        java.io.StringWriter sw = new java.io.StringWriter();
        error.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }
    
    /**
     * 查询执行状态
     *
     * @param executionId 执行ID
     * @return 执行记录
     */
    public AsyncRpcExecution getExecution(String executionId) {
        return storage.findById(executionId);
    }
    
    /**
     * 取消执行
     *
     * @param executionId 执行ID
     * @return 是否成功取消
     */
    public boolean cancel(String executionId) {
        if (executionId == null || executionId.isBlank()) return false;
        Submission task = active.get(executionId);
        if (task == null) {
            return cancelPending(executionId, read(executionId)) != null;
        }
        synchronized (task) {
            Snapshot cancelled = cancelPending(executionId, task.current);
            if (cancelled == null) {
                return false;
            }
            task.current = cancelled;
            return true;
        }
    }

    private static boolean sameExecution(String requested, Snapshot snapshot, String stage) {
        String actual = snapshot.execution() == null ? null : snapshot.execution().getExecutionId();
        if (requested.equals(actual)) return true;
        log.error("[AsyncRpc] 执行记录不匹配: requested={}, actual={}, stage={}", requested, actual, stage);
        return false;
    }

    private Snapshot cancelPending(String requested, Snapshot current) {
        if (current == null || !sameExecution(requested, current, "cancel")
                || current.execution().getStatus() != ExecutionStatus.PENDING) {
            return null;
        }
        var metadata = new HashMap<String, String>();
        if (current.execution().getMetadata() != null) {
            metadata.putAll(current.execution().getMetadata());
        }
        metadata.put("attempts", "0");
        metadata.put("stopReason", "cancelled");
        AsyncRpcExecution cancelled = current.execution().toBuilder().metadata(metadata)
                .status(ExecutionStatus.CANCELLED).finishTime(LocalDateTime.now()).build();
        return write(current, cancelled);
    }

    private AsyncRpcExecution createExecution(Class<?> interfaceClass, Method method, Object[] args) {
        String executionId = UUID.randomUUID().toString().replace("-", "");
        
        // 序列化参数
        String argsJson = null;
        try {
            argsJson = objectMapper.writeValueAsString(args);
        } catch (Exception e) {
            log.warn("[AsyncRpc] 序列化参数失败", e);
            argsJson = "[]";
        }
        
        return AsyncRpcExecution.builder()
                .executionId(executionId)
                .interfaceName(interfaceClass.getName())
                .methodName(method.getName())
                .status(ExecutionStatus.PENDING)
                .arguments(argsJson)
                .createTime(LocalDateTime.now())
                .metadata(new HashMap<>())
                .build();
    }

    @Override
    public void close() {
        timedCalls.close();
    }
}
