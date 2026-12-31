package io.nebula.rpc.grpc.client;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.grpc.ManagedChannel;
import io.nebula.rpc.core.context.RpcContext;
import io.nebula.rpc.grpc.config.GrpcRpcProperties;
import io.nebula.rpc.grpc.proto.GenericRpcServiceGrpc;
import io.nebula.rpc.grpc.proto.RpcRequest;
import io.nebula.rpc.grpc.proto.RpcResponse;
import io.nebula.rpc.grpc.test.TestRpcService;
import io.nebula.rpc.grpc.test.TestUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * GrpcRpcClient 测试类
 * 测试gRPC客户端的代理创建和调用功能
 */
@ExtendWith(MockitoExtension.class)
class GrpcRpcClientTest {

    @Mock
    private ManagedChannel mockChannel;

    @Mock
    private GenericRpcServiceGrpc.GenericRpcServiceBlockingStub mockStub;

    private GrpcRpcClient grpcRpcClient;
    private ObjectMapper objectMapper;
    private GrpcRpcProperties.ClientConfig clientConfig;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
        clientConfig = new GrpcRpcProperties.ClientConfig();
        clientConfig.setTarget("localhost:9081");
        clientConfig.setRequestTimeout(5000L);
        clientConfig.setRetryCount(0); // 禁用重试以简化测试
        clientConfig.setNegotiationType("plaintext");
        
        // 通过测试工厂注入，避免替换字段时遗留构造器创建的真实通道。
        var pool = new GrpcChannelPool(clientConfig, System::nanoTime,
                address -> new GrpcChannelPool.Entry(address, mockChannel, mockStub));
        grpcRpcClient = new GrpcRpcClient(objectMapper, clientConfig, pool);

        // Mock channel 行为
        lenient().when(mockChannel.isShutdown()).thenReturn(false);
        lenient().when(mockStub.withDeadlineAfter(anyLong(), any())).thenReturn(mockStub);
    }

    private interface ProfileService {
        TestUser update(String name, int version, boolean active, TestUser user, String note);
    }

    @Test
    void proxyPreservesDeclaredTypesAndArgumentOrder() {
        when(mockStub.call(any())).thenReturn(RpcResponse.newBuilder()
                .setSuccess(true).setResult("{\"id\":333,\"name\":\"ResultUser\",\"age\":32}").build());

        var user = new TestUser(123L, "ParamUser", 30);
        TestUser result = grpcRpcClient.createProxy(ProfileService.class)
                .update("draft", 42, true, user, null);

        var sent = ArgumentCaptor.forClass(RpcRequest.class);
        verify(mockStub).call(sent.capture());
        RpcRequest request = sent.getValue();
        assertThat(request.getRequestId()).isNotBlank();
        assertThat(request.getTimestamp()).isPositive();
        assertThat(request.getServiceName()).isEqualTo(ProfileService.class.getName());
        assertThat(request.getMethodName()).isEqualTo("update");
        assertThat(request.getParameterTypesList()).containsExactly(
                "java.lang.String", "int", "boolean", TestUser.class.getName(), "java.lang.String");
        assertThat(request.getParametersCount()).isEqualTo(5);
        assertThat(request.getParameterTypesCount()).isEqualTo(5);
        assertThat(request.getParametersList().subList(0, 3)).containsExactly("\"draft\"", "42", "true");
        assertThat(objectMapper.readTree(request.getParameters(3)))
                .isEqualTo(objectMapper.readTree("{\"id\":123,\"name\":\"ParamUser\",\"age\":30}"));
        assertThat(request.getParameters(4)).isEqualTo("null");
        assertThat(result).usingRecursiveComparison().isEqualTo(new TestUser(333L, "ResultUser", 32));
    }

    @Test
    void proxyPropagatesMetadataAndDecodesNullResult() {
        when(mockStub.call(any())).thenReturn(RpcResponse.newBuilder().setSuccess(true).setResult("null").build());
        var previous = RpcContext.getAll();
        try {
            RpcContext.set("traceId", "trace-123");
            RpcContext.set("userId", "user-456");
            assertThat(grpcRpcClient.createProxy(TestRpcService.class).getUser(123L)).isNull();
            var sent = ArgumentCaptor.forClass(RpcRequest.class);
            verify(mockStub).call(sent.capture());
            assertThat(sent.getValue().getMetadataMap())
                    .containsEntry("traceId", "trace-123").containsEntry("userId", "user-456");
        } finally {
            RpcContext.clear();
            RpcContext.setAll(previous);
        }
    }

    /**
     * 测试通过代理调用方法（成功场景）
     */
    @Test
    void testCallSuccess() throws Exception {
        // Mock gRPC 响应
        RpcResponse mockResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult("\"Hello, Test\"")
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class))).thenReturn(mockResponse);
        
        // 通过代理执行调用
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        String result = proxy.sayHello("Test");
        
        // 验证结果
        assertThat(result).isEqualTo("Hello, Test");
        
        // 验证 mock stub 被调用
        verify(mockStub, times(1)).call(any(RpcRequest.class));
    }

    /**
     * 测试通过代理调用方法（返回对象）
     */
    @Test
    void testCallWithObjectReturn() throws Exception {
        // 准备测试用户对象
        TestUser expectedUser = new TestUser(123L, "TestUser", 30);
        String userJson = objectMapper.writeValueAsString(expectedUser);
        
        // Mock gRPC 响应
        RpcResponse mockResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult(userJson)
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class))).thenReturn(mockResponse);
        
        // 通过代理执行调用
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        TestUser result = proxy.getUser(123L);
        
        // 验证结果
        assertThat(result.getId()).isEqualTo(123L);
        assertThat(result.getName()).isEqualTo("TestUser");
        assertThat(result.getAge()).isEqualTo(30);
    }

    /**
     * 测试调用失败场景
     */
    @Test
    void testCallFailure() {
        // Mock gRPC 响应（失败）
        RpcResponse mockResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(false)
                .setErrorCode("RPC_ERROR")
                .setErrorMessage("测试错误")
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class))).thenReturn(mockResponse);
        
        // 通过代理执行调用并验证异常
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        assertThatThrownBy(() -> proxy.sayHello("Test"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("gRPC RPC调用失败");
    }

    /**
     * 测试获取服务地址
     */
    @Test
    void testGetServiceAddress() {
        String address = grpcRpcClient.getServiceAddress("test-service");
        
        assertThat(address).isEqualTo("localhost:9081");
    }

    /**
     * 测试设置目标地址
     */
    @Test
    void testSetTargetAddress() {
        grpcRpcClient.setTargetAddress("http://192.168.1.100:9082");
        assertThat(grpcRpcClient.getServiceAddress("test-service")).isEqualTo("192.168.1.100:9082");
        verify(mockChannel, times(1)).shutdown();
    }

    /**
     * 测试关闭客户端
     */
    @Test
    void testClose() throws InterruptedException {
        // Mock shutdown 行为
        when(mockChannel.shutdown()).thenReturn(mockChannel);
        when(mockChannel.awaitTermination(anyLong(), any())).thenReturn(true);
        
        // 关闭客户端
        grpcRpcClient.close();
        
        // 验证 shutdown 被调用
        verify(mockChannel, times(1)).shutdown();
        verify(mockChannel, times(1)).awaitTermination(anyLong(), any());
    }

    /**
     * 测试通过代理调用多个参数的方法
     */
    @Test
    void testProxyInvocationWithMultipleParameters() throws Exception {
        // Mock gRPC 响应
        RpcResponse mockResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult("30")
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class))).thenReturn(mockResponse);
        
        // 创建代理并调用方法
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        Integer result = proxy.add(10, 20);
        
        // 验证结果
        assertThat(result).isEqualTo(30);
        
        // 验证 mock stub 被调用
        verify(mockStub, times(1)).call(any(RpcRequest.class));
    }

    // ========== 重试和超时测试 ==========

    /**
     * 测试RPC调用失败后的自动重试机制
     * 场景：第一次调用失败，第二次调用成功
     */
    @Test
    void testRetryOnFailure() throws Exception {
        // 配置重试
        clientConfig.setRetryCount(2);
        clientConfig.setRetryInterval(100L);
        
        // Mock第一次失败，第二次成功
        RpcResponse successResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult("\"Hello, Retry\"")
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class)))
                .thenThrow(new RuntimeException("第一次调用失败"))
                .thenReturn(successResponse);
        
        // 执行调用
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        String result = proxy.sayHello("Retry");
        
        // 验证结果
        assertThat(result).isEqualTo("Hello, Retry");
        
        // 验证调用了2次（第一次失败，第二次成功）
        verify(mockStub, times(2)).call(any(RpcRequest.class));
    }

    /**
     * 测试重试次数达到上限后抛出异常
     * 场景：所有重试都失败
     */
    @Test
    void testRetryExhausted() {
        // 配置重试
        clientConfig.setRetryCount(3);
        clientConfig.setRetryInterval(50L);
        
        // Mock所有调用都失败
        when(mockStub.call(any(RpcRequest.class)))
                .thenThrow(new RuntimeException("RPC调用失败"));
        
        // 执行调用并验证异常
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        assertThatThrownBy(() -> proxy.sayHello("Test"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("gRPC RPC调用失败");
        
        // 验证调用了4次（初始1次 + 重试3次）
        verify(mockStub, times(4)).call(any(RpcRequest.class));
    }

    /**
     * 测试请求超时场景
     * 场景：设置超时时间，模拟超时异常
     */
    @Test
    void testRequestTimeout() {
        // 配置短超时
        clientConfig.setRequestTimeout(100L);
        
        // Mock超时异常
        when(mockStub.call(any(RpcRequest.class)))
                .thenThrow(new io.grpc.StatusRuntimeException(
                        io.grpc.Status.DEADLINE_EXCEEDED.withDescription("超时")));
        
        // 执行调用并验证异常
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        assertThatThrownBy(() -> proxy.sayHello("Test"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("gRPC RPC调用失败");
        
        // 验证调用发生
        verify(mockStub, atLeastOnce()).call(any(RpcRequest.class));
    }

    /**
     * 测试不同异常的重试策略
     * 场景：网络异常应该重试，业务异常不应该重试（但当前实现会重试所有异常）
     */
    @Test
    void testRetryWithDifferentExceptions() throws Exception {
        // 配置重试
        clientConfig.setRetryCount(2);
        clientConfig.setRetryInterval(50L);
        
        // Mock UNAVAILABLE异常（网络不可用，应重试）
        RpcResponse successResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult("\"Hello, Network Retry\"")
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class)))
                .thenThrow(new io.grpc.StatusRuntimeException(
                        io.grpc.Status.UNAVAILABLE.withDescription("服务不可用")))
                .thenReturn(successResponse);
        
        // 执行调用
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        String result = proxy.sayHello("Network Retry");
        
        // 验证结果
        assertThat(result).isEqualTo("Hello, Network Retry");
        
        // 验证发生了重试
        verify(mockStub, times(2)).call(any(RpcRequest.class));
    }

    // ========== 泛型返回类型测试 ==========

    /**
     * 测试泛型返回类型支持
     * 场景：调用返回 List<TestUser> 的方法
     * 验证：泛型信息不丢失，能正确反序列化为 List<TestUser>
     */
    @Test
    void testGenericReturnType() throws Exception {
        // 准备测试用户列表
        List<TestUser> expectedUsers = List.of(
            new TestUser(1L, "Alice", 25),
            new TestUser(2L, "Bob", 30),
            new TestUser(3L, "Charlie", 35)
        );
        String usersJson = objectMapper.writeValueAsString(expectedUsers);
        
        // Mock gRPC 响应
        RpcResponse mockResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult(usersJson)
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class))).thenReturn(mockResponse);
        
        // 通过代理执行调用
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        List<TestUser> result = proxy.getUserList();
        
        // 验证结果
        assertThat(result).hasSize(3);
        
        // 验证第一个用户
        assertThat(result.get(0).getId()).isEqualTo(1L);
        assertThat(result.get(0).getName()).isEqualTo("Alice");
        assertThat(result.get(0).getAge()).isEqualTo(25);
        
        // 验证第二个用户
        assertThat(result.get(1).getId()).isEqualTo(2L);
        assertThat(result.get(1).getName()).isEqualTo("Bob");
        assertThat(result.get(1).getAge()).isEqualTo(30);
        
        // 验证第三个用户
        assertThat(result.get(2).getId()).isEqualTo(3L);
        assertThat(result.get(2).getName()).isEqualTo("Charlie");
        assertThat(result.get(2).getAge()).isEqualTo(35);
        
        // 验证 mock stub 被调用
        verify(mockStub, times(1)).call(any(RpcRequest.class));
    }

    /**
     * 测试泛型返回类型 - 空列表场景
     * 场景：返回空的 List<TestUser>
     * 验证：能正确处理空列表
     */
    @Test
    void testGenericReturnTypeWithEmptyList() throws Exception {
        // 准备空列表
        List<TestUser> expectedUsers = List.of();
        String usersJson = objectMapper.writeValueAsString(expectedUsers);
        
        // Mock gRPC 响应
        RpcResponse mockResponse = RpcResponse.newBuilder()
                .setRequestId("test-request-id")
                .setSuccess(true)
                .setResult(usersJson)
                .setTimestamp(System.currentTimeMillis())
                .build();
        
        when(mockStub.call(any(RpcRequest.class))).thenReturn(mockResponse);
        
        // 通过代理执行调用
        TestRpcService proxy = grpcRpcClient.createProxy(TestRpcService.class);
        List<TestUser> result = proxy.getUserList();
        
        // 验证结果
        assertThat(result).isEmpty();
        
        // 验证 mock stub 被调用
        verify(mockStub, times(1)).call(any(RpcRequest.class));
    }
}
