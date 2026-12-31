package io.nebula.rpc.async.execution;

import com.alibaba.nacos.api.config.ConfigService;
import io.nebula.rpc.async.storage.nacos.NacosAsyncExecutionStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NacosExecutionStorageTest {

    @Test
    void lateUpdatesCannotReplaceCancellationOrOverrideAnotherRevision() throws Exception {
        var config = mock(ConfigService.class);
        var mapper = JsonMapper.builder().build();
        var storage = new NacosAsyncExecutionStorage(config, mapper, "test");
        var cancelled = AsyncRpcExecution.builder().executionId("id").status(ExecutionStatus.CANCELLED).build();
        when(config.getConfig(anyString(), anyString(), anyLong())).thenReturn(
                mapper.writeValueAsString(cancelled),
                mapper.writeValueAsString(cancelled.toBuilder().status(ExecutionStatus.RUNNING).build()));
        assertThatThrownBy(() -> storage.updateStatus("id", ExecutionStatus.RUNNING))
                .isInstanceOf(IllegalStateException.class);
        when(config.publishConfigCas(anyString(), anyString(), anyString(), anyString())).thenReturn(false);
        assertThatThrownBy(() -> storage.updateResult("id", "late")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> storage.updateError("id", new Exception("late")))
                .isInstanceOf(IllegalStateException.class);
        verify(config, times(2)).publishConfigCas(anyString(), anyString(), anyString(), anyString());
        verify(config, never()).publishConfig(anyString(), anyString(), anyString());
    }
}
