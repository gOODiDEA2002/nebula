package io.nebula.rpc.grpc;

import io.grpc.stub.StreamObserver;
import io.nebula.rpc.core.annotation.RpcService;
import io.nebula.rpc.core.context.RpcContext;
import io.nebula.rpc.grpc.proto.RpcRequest;
import io.nebula.rpc.grpc.proto.RpcResponse;
import io.nebula.rpc.grpc.server.GrpcRpcServer;
import io.nebula.rpc.grpc.test.ComplexUser;
import io.nebula.rpc.grpc.test.TestUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 用固定报文验证服务端参数转换和响应，避免客户端与服务端的转换错误互相抵消。 */
@ExtendWith(MockitoExtension.class)
class RpcMessageConverterTest {
    private static final String OWNER = "{\"id\":123,\"name\":\"ParamUser\",\"age\":30}";
    private final ProfileService service = new ProfileService();
    private final JsonMapper mapper = JsonMapper.builder().build();
    @Mock private ApplicationContext context;
    @Mock private StreamObserver<RpcResponse> observer;

    public interface Profiles {
        ComplexUser update(String name, int version, boolean enabled, TestUser owner, ComplexUser profile);
    }

    private record Update(String name, int version, boolean enabled, TestUser owner, ComplexUser profile) {}

    @RpcService(Profiles.class)
    public static class ProfileService implements Profiles {
        private Update received;
        private Map<String, String> metadata;

        @Override
        public ComplexUser update(String name, int version, boolean enabled, TestUser owner, ComplexUser profile) {
            metadata = RpcContext.getAll();
            if (owner == null) {
                throw new IllegalArgumentException("缺少用户");
            }
            received = new Update(name, version, enabled, owner, profile);
            return profile;
        }
    }

    private RpcResponse update(String owner, String profile) {
        when(context.getBeansWithAnnotation(RpcService.class)).thenReturn(Map.of("profiles", service));
        var server = new GrpcRpcServer(mapper);
        server.setApplicationContext(context);
        var request = RpcRequest.newBuilder()
                .setRequestId("req-001").setServiceName(Profiles.class.getName()).setMethodName("update")
                .putMetadata("traceId", "trace-123").putMetadata("userId", "user-456")
                .addAllParameterTypes(List.of("java.lang.String", "int", "boolean",
                        TestUser.class.getName(), ComplexUser.class.getName()))
                .addAllParameters(List.of("\"draft\"", "42", "true", owner, profile))
                .build();

        server.call(request, observer);
        assertThat(service.metadata).containsEntry("traceId", "trace-123").containsEntry("userId", "user-456");
        assertThat(RpcContext.getAll()).isEmpty();

        var reply = ArgumentCaptor.forClass(RpcResponse.class);
        verify(observer).onNext(reply.capture());
        verify(observer).onCompleted();
        RpcResponse response = reply.getValue();
        assertThat(response.getRequestId()).isEqualTo("req-001");
        assertThat(response.getTimestamp()).isPositive();
        return response;
    }

    @Test
    void serverPreservesNestedTypesAndOrder() {
        String profile = """
                {"id":1001,"name":"ComplexUser",
                 "address":{"street":"123 Main St","city":"New York","zipCode":"10001"},
                 "orders":[{"orderId":"ORD-001","amount":99.99,"status":"COMPLETED"},
                           {"orderId":"ORD-002","amount":79.99,"status":"SHIPPED"}],
                 "metadata":{"vipLevel":"Gold","registeredYear":"2020"}}
                """;
        RpcResponse response = update(OWNER, profile);
        assertThat(response.getSuccess()).isTrue();
        var expected = new ComplexUser(1001L, "ComplexUser",
                new ComplexUser.Address("123 Main St", "New York", "10001"),
                List.of(new ComplexUser.Order("ORD-001", 99.99, "COMPLETED"),
                        new ComplexUser.Order("ORD-002", 79.99, "SHIPPED")),
                Map.of("vipLevel", "Gold", "registeredYear", "2020"));
        assertThat(service.received).usingRecursiveComparison().isEqualTo(
                new Update("draft", 42, true, new TestUser(123L, "ParamUser", 30), expected));
        assertThat(mapper.readTree(response.getResult())).isEqualTo(mapper.readTree(profile));
    }

    @Test
    void serverRetainsExplicitNullFields() {
        String profile = """
                {"id":3001,"name":"UserWithNulls","address":null,"orders":null,"metadata":null}
                """;
        RpcResponse response = update(OWNER, profile);
        assertThat(response.getSuccess()).isTrue();
        assertThat(service.received.profile()).usingRecursiveComparison()
                .isEqualTo(new ComplexUser(3001L, "UserWithNulls", null, null, null));
        assertThat(mapper.readTree(response.getResult())).isEqualTo(mapper.readTree(profile));
    }

    @Test
    void serverReportsOriginalServiceFailure() {
        RpcResponse response = update("null", "null");
        assertThat(response.getSuccess()).isFalse();
        assertThat(response.getErrorCode()).isEqualTo("RPC_CALL_ERROR");
        assertThat(response.getErrorMessage()).isEqualTo("缺少用户");
        assertThat(response.getStackTrace()).contains("IllegalArgumentException", "RpcMessageConverterTest.java");
    }
}
