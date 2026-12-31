package io.nebula.rpc.async.storage.nacos;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.exception.NacosException;
import io.nebula.rpc.async.execution.AsyncRpcExecution;
import io.nebula.rpc.async.execution.ExecutionStatus;
import io.nebula.rpc.async.storage.ConditionalAsyncExecutionStorage;
import org.springframework.util.DigestUtils;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.function.Consumer;

/**
 * Nacos存储实现（默认）
 * 
 * <p>零配置存储方案，复用已有的Nacos连接
 * 
 * @author Nebula Framework
 * @since 2.1.0
 */
@RequiredArgsConstructor
public class NacosAsyncExecutionStorage implements ConditionalAsyncExecutionStorage {
    
    private final ConfigService nacosConfigService;
    private final ObjectMapper objectMapper;
    private final String appName;
    
    private static final long TIMEOUT_MS = 3000;
    
    @Override
    public void save(AsyncRpcExecution execution) {
        create(execution);
    }

    @Override
    public Snapshot create(AsyncRpcExecution execution) {
        String content = objectMapper.writeValueAsString(execution);
        try {
            if (!nacosConfigService.publishConfig(getDataId(execution.getExecutionId()), getGroup(), content)) {
                throw new IllegalStateException("Nacos 未确认写入");
            }
            return snapshot(execution, content);
        } catch (NacosException e) {
            throw new IllegalStateException("保存异步执行记录失败", e);
        }
    }

    @Override
    public AsyncRpcExecution findById(String executionId) {
        Snapshot current = findSnapshot(executionId);
        return current == null ? null : current.execution();
    }

    @Override
    public Snapshot findSnapshot(String executionId) {
        try {
            String content = nacosConfigService.getConfig(getDataId(executionId), getGroup(), TIMEOUT_MS);
            return content == null ? null : snapshot(objectMapper.readValue(content, AsyncRpcExecution.class), content);
        } catch (NacosException e) {
            throw new IllegalStateException("查询异步执行记录失败", e);
        }
    }

    @Override
    public Snapshot replace(Snapshot expected, AsyncRpcExecution update) {
        if (!update.getExecutionId().equals(expected.execution().getExecutionId())) {
            throw new IllegalArgumentException("异步执行 ID 不一致");
        }
        String content = objectMapper.writeValueAsString(update);
        try {
            boolean saved = nacosConfigService.publishConfigCas(
                    getDataId(update.getExecutionId()), getGroup(), content, expected.version());
            return saved ? snapshot(update, content) : null;
        } catch (NacosException e) {
            throw new IllegalStateException("更新异步执行记录失败", e);
        }
    }

    private Snapshot snapshot(AsyncRpcExecution execution, String content) {
        return new Snapshot(execution, DigestUtils.md5DigestAsHex(content.getBytes(StandardCharsets.UTF_8)));
    }

    @Override
    public void updateStatus(String executionId, ExecutionStatus status) {
        update(executionId, execution -> {
            if (status == ExecutionStatus.PENDING ||
                    (execution.getStatus() == ExecutionStatus.RUNNING && status == ExecutionStatus.CANCELLED)) {
                throw new IllegalStateException("不允许的状态变更: " + execution.getStatus() + " -> " + status);
            }
            if (status == ExecutionStatus.RUNNING) {
                if (execution.getStartTime() == null) {
                    execution.setStartTime(LocalDateTime.now());
                }
            } else {
                execution.setFinishTime(LocalDateTime.now());
            }
            execution.setStatus(status);
        });
    }

    @Override
    public void updateResult(String executionId, Object result) {
        update(executionId, execution -> {
            execution.setResult(objectMapper.writeValueAsString(result));
            execution.setFinishTime(LocalDateTime.now());
        });
    }

    @Override
    public void updateError(String executionId, Throwable error) {
        update(executionId, execution -> {
            execution.setErrorMessage(error.getMessage());
            execution.setErrorStack(getStackTrace(error));
            execution.setFinishTime(LocalDateTime.now());
        });
    }

    private void update(String executionId, Consumer<AsyncRpcExecution> change) {
        Snapshot current = findSnapshot(executionId);
        if (current == null) {
            return;
        }
        ExecutionStatus status = current.execution().getStatus();
        if (status != ExecutionStatus.PENDING && status != ExecutionStatus.RUNNING) {
            throw new IllegalStateException("异步执行已结束: " + executionId);
        }
        AsyncRpcExecution next = current.execution().toBuilder().build();
        change.accept(next);
        if (replace(current, next) == null) {
            throw new IllegalStateException("异步执行记录已变化: " + executionId);
        }
    }

    private String getGroup() {
        return "ASYNC_RPC_" + appName;
    }
    
    private String getDataId(String executionId) {
        return "execution_" + executionId;
    }
    
    private String getStackTrace(Throwable error) {
        StringWriter sw = new StringWriter();
        error.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }
}
