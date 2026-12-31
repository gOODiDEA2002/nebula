package io.nebula.rpc.http.server;

import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.discovery.core.ServiceInstance;
import io.nebula.rpc.core.annotation.RemoteService;
import io.nebula.rpc.core.discovery.ServiceDiscoveryRpcClient;
import io.nebula.rpc.core.message.RpcRequest;
import io.nebula.rpc.core.scan.RpcClientFactoryBean;
import io.nebula.rpc.http.client.HttpRpcClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = HttpRpcAuthTokenRoundTripTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"nebula.rpc.http.server.auth-token=secret-token", "server.address=127.0.0.1"})
class HttpRpcOverloadTest {

    @RemoteService("overloads")
    interface Service {
        String value(String text);
        List<Item> value(Integer number);
        String value();
        String mode(int number);
        String mode(Integer number);
        String collection(List<String> items);
    }

    record Item(Integer number) {}

    static class ServiceImpl implements Service {
        final AtomicInteger calls = new AtomicInteger();
        public String value(String text) { calls.incrementAndGet(); return "text:" + text; }
        public List<Item> value(Integer number) { calls.incrementAndGet(); return List.of(new Item(number)); }
        public String value() { calls.incrementAndGet(); return "empty"; }
        public String mode(int number) { return "int"; }
        public String mode(Integer number) { return "Integer"; }
        public String collection(List<String> items) { return items.getFirst(); }
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired HttpRpcController controller;
    @Autowired HttpRpcServer server;

    private final ServiceImpl service = new ServiceImpl();
    private final ConcurrentLinkedQueue<String> signatures = new ConcurrentLinkedQueue<>();
    private HttpRpcClient client;

    @BeforeEach
    void register() {
        server.registerService(Service.class, service);
        RestClient http = RestClient.builder().requestInterceptor((request, body, execution) -> {
            RpcRequest rpc = mapper.readValue(body, RpcRequest.class);
            signatures.add(String.join(",", rpc.getParameterTypes()));
            return execution.execute(request, body);
        }).build();
        client = new HttpRpcClient(http, "http://127.0.0.1:" + port, Runnable::run, mapper, "secret-token");
    }

    @Test
    void callResolvesEachArgumentListIndependently() {
        for (boolean reverse : List.of(false, true)) {
            if (reverse) {
                assertThat(client.<List<Item>>call(Service.class, "value", 2)).containsExactly(new Item(2));
            }
            assertThat(client.<String>call(Service.class, "value", "x")).isEqualTo("text:x");
            assertThat(client.<List<Item>>call(Service.class, "value", 7)).containsExactly(new Item(7));
        }
        assertThat(client.<String>call(Service.class, "mode", 7)).isEqualTo("Integer");
        assertThat(client.<String>call(Service.class, "collection", new ArrayList<>(List.of("a")))).isEqualTo("a");
        assertThat(signatures).containsExactly("java.lang.String", "java.lang.Integer", "java.lang.Integer",
                "java.lang.String", "java.lang.Integer", "java.lang.Integer", "java.util.List");
    }

    @Test
    void concurrentCallsDoNotShareAnOverload() throws Exception {
        try (var executor = Executors.newFixedThreadPool(4)) {
            var results = new ArrayList<java.util.concurrent.Future<Object>>();
            for (int i = 0; i < 12; i++) {
                Object input = i % 2 == 0 ? "x" : 42;
                results.add(executor.submit(() -> client.call(Service.class, "value", input)));
            }
            for (int i = 0; i < results.size(); i++) {
                assertThat(results.get(i).get()).isEqualTo(i % 2 == 0 ? "text:x" : List.of(new Item(42)));
            }
        }
    }

    @Test
    void proxiesKeepDeclaredTypesThroughDiscovery() throws Exception {
        ServiceDiscovery discovery = mock(ServiceDiscovery.class);
        ServiceInstance target = ServiceInstance.builder().protocol("http").ip("127.0.0.1").port(port).build();
        when(discovery.getInstances("overloads", true)).thenReturn(List.of(target));
        when(discovery.getInstances(Service.class.getName(), true)).thenReturn(List.of(target));
        Service direct = client.createProxy(Service.class);
        assertThat(direct.value((String) null)).isEqualTo("text:null");
        client.setTargetAddress("http://127.0.0.1:1");
        ServiceDiscoveryRpcClient routed = new ServiceDiscoveryRpcClient(discovery, List::getFirst, client, null);
        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getBean("serviceDiscoveryRpcClient")).thenReturn(routed);
        RpcClientFactoryBean factory = new RpcClientFactoryBean();
        factory.setApplicationContext(context);
        factory.setType(Service.class);
        Service proxy = (Service) factory.getObject();
        assertThat(proxy.value((Integer) null)).containsExactly(new Item(null));
        assertThat(proxy.value((String) null)).isEqualTo("text:null");
        assertThat(proxy.mode(4)).isEqualTo("int");
        assertThat(routed.createProxy(Service.class).mode(Integer.valueOf(4))).isEqualTo("Integer");
        assertThat(signatures).containsExactly("java.lang.String", "java.lang.Integer", "java.lang.String",
                "int", "java.lang.Integer");
        assertThat(client.getServiceAddress("unused")).isEqualTo("http://127.0.0.1:1/unused");
    }

    @Test
    void asyncNameCallsResolveInReverseOrder() {
        assertThat(client.<List<Item>>callAsync(Service.class, "value", 1).join()).containsExactly(new Item(1));
        assertThat(client.<String>callAsync(Service.class, "value", "x").join()).isEqualTo("text:x");
        assertThat(signatures).containsExactly("java.lang.Integer", "java.lang.String");
    }

    @Test
    void ambiguousOrIncompatibleValuesAreRejectedBeforeSending() {
        assertThatIllegalArgumentException().isThrownBy(() -> client.call(Service.class, "value", (Object) null));
        assertThatIllegalArgumentException().isThrownBy(() -> client.call(Service.class, "value", 2.5));
        assertThatIllegalArgumentException().isThrownBy(() ->
                client.callWithMethod(Service.class, Service.class.getMethod("mode", int.class), (Object) null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                client.callWithMethod(Service.class, Service.class.getMethod("value"), 1));
        assertThat(signatures).isEmpty();
        assertThat(service.calls.get()).isZero();
    }

    @Test
    void serverRejectsAmbiguityAndMismatchedSignaturesButUsesActualArityForLegacyCalls() {
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.addHeader(HttpRpcController.AUTH_TOKEN_HEADER, "secret-token");
        RpcRequest rpc = RpcRequest.builder().serviceName(Service.class.getName()).methodName("value")
                .parameters(new Object[]{"12"}).parameterTypes(new String[]{"unknown"}).build();
        assertThat(controller.handleRpcRequest(rpc, http).getStatusCode().is4xxClientError()).isTrue();
        rpc.setParameterTypes(null);
        assertThat(controller.handleRpcRequest(rpc, http).getStatusCode().is4xxClientError()).isTrue();
        rpc.setParameterTypes(new String[0]);
        assertThat(controller.handleRpcRequest(rpc, http).getStatusCode().is4xxClientError()).isTrue();
        assertThat(service.calls.get()).isZero();
        rpc.setParameterTypes(null);
        rpc.setParameters(null);
        assertThat(controller.handleRpcRequest(rpc, http).getBody().getResult()).isEqualTo("empty");
        assertThat(service.calls.get()).isOne();
    }
}
