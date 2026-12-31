package io.nebula.rpc.async.execution;

import io.nebula.rpc.async.annotation.AsyncRpc;
import io.nebula.rpc.async.storage.AsyncExecutionStorage;
import io.nebula.rpc.core.annotation.RemoteService;
import io.nebula.rpc.core.client.RpcClient;
import io.nebula.rpc.core.context.RpcContextHolder;
import io.nebula.rpc.core.scan.RpcClientFactoryBean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import io.nebula.rpc.core.client.RpcNotDispatchedException;
import java.net.ConnectException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AsyncRpcOverloadTest {
    @RemoteService("service")
    interface Service {
        String lookup(String text);
        String lookup(Integer id);
        @AsyncRpc AsyncRpcResult<String> lookupAsync(Integer id);
        @AsyncRpc(retry = true, maxRetries = 2) AsyncRpcResult<String> lookupAsync(String text);
        @AsyncRpc(timeout = 1) AsyncRpcResult<String> timedAsync();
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
        assertThat(proxy.lookupAsync((Integer) null).getExecutionId()).isNotBlank();
        queued.get().run();
        verify(client).callWithMethod(Service.class, Service.class.getMethod("lookup", Integer.class), (Object) null);
    }

    @Test
    void proxyRetainsRetryAnnotationAndMappedMethodAndRestoresContext() throws Exception {
        var storage = mock(AsyncExecutionStorage.class);
        var last = new AtomicReference<AsyncRpcExecution>();
        doAnswer(invocation -> {
            last.set(invocation.getArgument(0));
            return null;
        }).when(storage).save(any());
        var manager = new AsyncRpcExecutionManager(storage, Runnable::run, JsonMapper.builder().build());
        var context = mock(ApplicationContext.class);
        var client = mock(RpcClient.class);
        when(context.getBean("asyncRpcExecutionManager")).thenReturn(manager);
        when(context.getBean("serviceDiscoveryRpcClient")).thenReturn(client);
        var target = Service.class.getMethod("lookup", String.class);
        when(client.callWithMethod(Service.class, target, "a"))
                .thenThrow(new RpcNotDispatchedException("建连被拒", new ConnectException())).thenReturn("ok");
        when(client.callWithMethod(Service.class, target, "b"))
                .thenThrow(new RuntimeException(new ConnectException())).thenReturn("不得重放");
        var factory = new RpcClientFactoryBean();
        factory.setType(Service.class);
        factory.setApplicationContext(context);
        Service proxy = (Service) factory.getObject();
        RpcContextHolder.setServiceName("outer");
        try {
            String id = proxy.lookupAsync("a").getExecutionId();
            verify(client, times(2)).callWithMethod(Service.class, target, "a");
            assertThat(last.get().getExecutionId()).isEqualTo(id);
            assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.SUCCESS);
            assertThat(last.get().getMetadata()).containsEntry("attempts", "2").containsEntry("stopReason", "success");
            proxy.lookupAsync("b");
            verify(client, times(1)).callWithMethod(Service.class, target, "b");
            assertThat(last.get().getStatus()).isEqualTo(ExecutionStatus.FAILED);
            assertThat(last.get().getMetadata()).containsEntry("attempts", "1");
            assertThat(RpcContextHolder.isSingleAttempt()).isFalse();
            assertThat(RpcContextHolder.getServiceName()).isEqualTo("outer");
        } finally {
            RpcContextHolder.clear();
        }
    }

    @Test
    void missingManagerOnlyAllowsPlainFallback() throws Exception {
        var context = mock(ApplicationContext.class);
        var client = mock(RpcClient.class);
        when(context.getBean("asyncRpcExecutionManager"))
                .thenThrow(new NoSuchBeanDefinitionException("asyncRpcExecutionManager"));
        when(context.getBean("serviceDiscoveryRpcClient")).thenReturn(client);
        var factory = new RpcClientFactoryBean();
        factory.setType(Service.class);
        factory.setApplicationContext(context);
        Service proxy = (Service) factory.getObject();
        assertThatThrownBy(proxy::timedAsync).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> proxy.lookupAsync("a")).isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verifyNoInteractions(client);
        proxy.lookupAsync(42);
        verify(client).callWithMethod(Service.class, Service.class.getMethod("lookupAsync", Integer.class), 42);
    }
}
