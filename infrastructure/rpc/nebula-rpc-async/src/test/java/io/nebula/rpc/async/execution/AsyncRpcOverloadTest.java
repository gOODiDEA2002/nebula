package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.annotation.AsyncRpc;
import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import io.nebula.rpc.core.annotation.RemoteService;
import io.nebula.rpc.core.client.RpcClient;
import io.nebula.rpc.core.scan.RpcClientFactoryBean;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AsyncRpcOverloadTest {
    @RemoteService("service")
    interface Service {
        String lookup(String text);
        String lookup(Integer id);
        @AsyncRpc AsyncRpcResult<String> lookupAsync(Integer id);
    }

    @Test
    void submissionExceptionCannotTriggerSyncFallback() throws Exception {
        AsyncExecutionStorage storage = mock(AsyncExecutionStorage.class);
        java.util.concurrent.atomic.AtomicReference<Runnable> accepted = new AtomicReference<>();
        AsyncRpcExecutionManager manager = new AsyncRpcExecutionManager(storage, task -> {
            accepted.set(task);
            throw new IllegalStateException("提交结果未知");
        }, JsonMapper.builder().build());
        ApplicationContext context = mock(ApplicationContext.class);
        RpcClient client = mock(RpcClient.class);
        when(context.getBean("asyncRpcExecutionManager")).thenReturn(manager);
        when(context.getBean("serviceDiscoveryRpcClient")).thenReturn(client);
        RpcClientFactoryBean factory = new RpcClientFactoryBean();
        factory.setType(Service.class);
        factory.setApplicationContext(context);
        Service proxy = (Service) factory.getObject();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> proxy.lookupAsync(42))
                .isInstanceOf(IllegalStateException.class).hasMessage("提交结果未知");
        org.mockito.Mockito.verifyNoInteractions(client);
        accepted.get().run();
        verify(client).callWithMethod(Service.class, Service.class.getMethod("lookup", Integer.class), 42);
    }

    @Test
    void asyncTaskCarriesMappedSyncSignatureEvenForNull() throws Exception {
        AtomicReference<Runnable> queued = new AtomicReference<>();
        AsyncRpcExecutionManager manager = new AsyncRpcExecutionManager(
                mock(AsyncExecutionStorage.class), queued::set, JsonMapper.builder().build());
        ApplicationContext context = mock(ApplicationContext.class);
        RpcClient client = mock(RpcClient.class);
        when(context.getBean("asyncRpcExecutionManager")).thenReturn(manager);
        when(context.getBean("serviceDiscoveryRpcClient")).thenReturn(client);
        RpcClientFactoryBean factory = new RpcClientFactoryBean();
        factory.setType(Service.class);
        factory.setApplicationContext(context);

        Service proxy = (Service) factory.getObject();
        assertThat(proxy.lookupAsync(null).getExecutionId()).isNotBlank();
        queued.get().run();
        verify(client).callWithMethod(Service.class, Service.class.getMethod("lookup", Integer.class), (Object) null);
    }
}
