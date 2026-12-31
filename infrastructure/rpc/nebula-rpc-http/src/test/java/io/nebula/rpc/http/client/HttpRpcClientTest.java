package io.nebula.rpc.http.client;

import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.discovery.core.ServiceDiscoveryException;
import io.nebula.discovery.core.ServiceInstance;
import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.rpc.core.context.RpcContextHolder;
import io.nebula.rpc.core.discovery.ServiceDiscoveryRpcClient;
import io.nebula.rpc.core.message.RpcRequest;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * HttpRpcClient 单元测试
 */
class HttpRpcClientTest {
    
    private HttpRpcClient rpcClient;
    
    @BeforeEach
    void setUp() {
        RestClient restClient = RestClient.builder().build();
        Executor executor = Executors.newFixedThreadPool(2);
        ObjectMapper objectMapper = JsonMapper.builder().build();
        rpcClient = new HttpRpcClient(restClient, "http://localhost:8080", executor, objectMapper);
    }
    
    @Test
    void testClientInitialization() {
        assertThat(rpcClient).isNotNull();
    }
    
    @Test
    void testSetTargetAddress() {
        rpcClient.setTargetAddress("192.168.1.100:8080");
        assertThat(rpcClient.getServiceAddress("test")).startsWith("http://192.168.1.100:8080");
    }

    interface Service {
        String read();
    }

    @Test
    void discoveryAndHttpPreserveOnlyConfirmedNonDelivery() throws Exception {
        var mapper = JsonMapper.builder().build();
        var discovery = mock(ServiceDiscovery.class);
        var target = ServiceInstance.builder().protocol("http").ip("127.0.0.1").port(8080).build();
        when(discovery.getInstances(Service.class.getName(), true))
                .thenReturn(List.of()).thenThrow(new ServiceDiscoveryException("鉴权失败")).thenReturn(List.of(target));
        var http = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertThat(mapper.readValue(body, RpcRequest.class).getTimeout()).isEqualTo(500);
            throw new ConnectException("拒绝连接");
        }).build();
        var client = new HttpRpcClient(http, "http://127.0.0.1:8080", Runnable::run, mapper);
        var routed = new ServiceDiscoveryRpcClient(discovery, List::getFirst, client, null);
        assertThatThrownBy(() -> routed.call(Service.class, "read")).isInstanceOf(RpcNotDispatchedException.class);
        assertThatThrownBy(() -> routed.call(Service.class, "read")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RpcContextHolder.singleAttempt(() -> TimeUnit.MILLISECONDS.toNanos(500),
                () -> routed.call(Service.class, "read")))
                .isInstanceOf(RpcNotDispatchedException.class).hasRootCauseInstanceOf(ConnectException.class);
    }

    @Test
    void apacheClientRefusalRemainsTyped() throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        try (var transport = HttpClients.createDefault()) {
            var http = RestClient.builder().requestFactory(new HttpComponentsClientHttpRequestFactory(transport)).build();
            var client = new HttpRpcClient(http, "http://127.0.0.1:" + port, Runnable::run, JsonMapper.builder().build());
            assertThatThrownBy(() -> client.call(Service.class, "read")).isInstanceOf(RpcNotDispatchedException.class);
        }
    }

    @Test
    void disconnectAfterRequestDoesNotBecomeRetryable() {
        var http = RestClient.builder().requestInterceptor((request, body, execution) -> {
            throw new SocketException("Connection refused");
        }).build();
        var client = new HttpRpcClient(http, "http://127.0.0.1:8080", Runnable::run, JsonMapper.builder().build());
        assertThatThrownBy(() -> client.call(Service.class, "read"))
                .isInstanceOf(RuntimeException.class).isNotInstanceOf(RpcNotDispatchedException.class);
    }
}
