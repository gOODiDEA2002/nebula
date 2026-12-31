package io.nebula.rpc.async.storage;

import io.nebula.rpc.async.execution.AsyncRpcExecution;

/**
 * 支持跨进程条件写入的可选存储能力。版本来自实际保存的内容，不从反序列化对象重新推算。
 */
public interface ConditionalAsyncExecutionStorage extends AsyncExecutionStorage {

    record Snapshot(AsyncRpcExecution execution, String version) {}

    /** 新建待执行记录。只有返回已保存的快照才允许投递任务。 */
    Snapshot create(AsyncRpcExecution pending);

    /** 记录尚不可见时返回 null。 */
    Snapshot findSnapshot(String executionId);

    /** 只替换预期版本，未确认写入时返回 null 或抛出存储异常。 */
    Snapshot replace(Snapshot expected, AsyncRpcExecution update);
}
