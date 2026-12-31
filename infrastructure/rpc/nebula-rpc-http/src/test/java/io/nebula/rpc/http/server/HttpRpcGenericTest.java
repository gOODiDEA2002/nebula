package io.nebula.rpc.http.server;

import io.nebula.rpc.core.message.RpcRequest;
import io.nebula.rpc.core.message.RpcResponse;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HttpRpcGenericTest {
    public record Item(String name) {}

    public interface Parent<T> {
        String save(T item);
        String nested(List<List<T>> items);
        String array(T[] items);
        String plain(Object input);
    }
    public interface Service extends Parent<Item> {}

    public static class Base<T> {
        public String nested(List<List<T>> items) { return items.getFirst().getFirst().getClass().getSimpleName(); }
        public String array(T[] items) { return items.getClass().getComponentType().getSimpleName(); }
        public String plain(Object input) { return input instanceof Map ? "map" : "other"; }
    }
    public static class Impl extends Base<Item> implements Service {
        public String save(Item item) { return item == null ? "empty" : item.name(); }
    }

    private final HttpRpcServer server = new HttpRpcServer();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final HttpRpcController controller = new HttpRpcController(server, mapper);

    private ResponseEntity<RpcResponse> send(String name, Class<?> parameter, Object value) {
        var request = RpcRequest.builder().serviceName("svc").methodName(name)
                .parameterTypes(parameter == null ? null : new String[]{parameter.getName()})
                .parameters(new Object[]{value}).build();
        var wire = mapper.readValue(mapper.writeValueAsBytes(request), RpcRequest.class);
        return controller.handleRpcRequest(wire, new MockHttpServletRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "jdk", "cglib", "plainJdk"})
    void genericArgumentsAreResolvedWithoutBypassingProxy(String mode) {
        var calls = new AtomicInteger();
        Service service = new Impl();
        if (mode.equals("plainJdk")) {
            var delegate = service;
            service = (Service) java.lang.reflect.Proxy.newProxyInstance(Service.class.getClassLoader(),
                    new Class<?>[]{Service.class}, (proxy, method, args) -> {
                        calls.incrementAndGet();
                        return method.invoke(delegate, args);
                    });
        } else if (!mode.equals("direct")) {
            var factory = new ProxyFactory(service);
            factory.setProxyTargetClass(mode.equals("cglib"));
            factory.addAdvice((MethodInterceptor) invocation -> {
                calls.incrementAndGet();
                return invocation.proceed();
            });
            service = (Service) factory.getProxy();
        }
        server.registerService("svc", Service.class, service);
        Item item = new Item("ok");
        assertThat(send("save", Object.class, item).getBody().getResult()).isEqualTo("ok");
        assertThat(send("save", null, item).getBody().getResult()).isEqualTo("ok");
        assertThat(send("save", Object.class, null).getBody().getResult()).isEqualTo("empty");
        assertThat(send("nested", List.class, List.of(List.of(item))).getBody().getResult()).isEqualTo("Item");
        assertThat(send("array", Object[].class, new Item[]{item}).getBody().getResult()).isEqualTo("Item");
        assertThat(send("plain", Object.class, item).getBody().getResult()).isEqualTo("map");
        assertThat(send("save", Object.class, List.of(item)).getStatusCode().value()).isEqualTo(400);
        assertThat(calls.get()).isEqualTo(mode.equals("direct") ? 0 : 6);
    }

    @Test
    void unboundTypeCannotSilentlyBecomeObject() {
        server.registerService("svc", Base.class, new Base<>());
        assertThat(send("nested", List.class, List.of(List.of(new Item("a")))).getStatusCode().value()).isEqualTo(400);
    }

    public interface Overloaded extends Service {
        String save(String value);
        String array(String[] values);
    }

    public static class OverloadedImpl extends Impl implements Overloaded {
        public String save(String value) { return "text-" + value; }
        public String array(String[] values) { return "strings"; }
        public String hidden(Item value) { return "hidden"; }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "jdk", "cglib", "plainJdk"})
    void resolvesConcreteSignaturesOnExposedOverloads(String mode) {
        var target = new OverloadedImpl();
        var calls = new AtomicInteger();
        Overloaded service = target;
        if (mode.equals("plainJdk")) {
            service = (Overloaded) java.lang.reflect.Proxy.newProxyInstance(Overloaded.class.getClassLoader(),
                    new Class<?>[]{Overloaded.class}, (proxy, method, args) -> {
                        calls.incrementAndGet();
                        return method.invoke(target, args);
                    });
        } else if (!mode.equals("direct")) {
            var factory = new ProxyFactory(target);
            factory.setProxyTargetClass(mode.equals("cglib"));
            factory.addAdvice((MethodInterceptor) call -> {
                calls.incrementAndGet();
                return call.proceed();
            });
            service = (Overloaded) factory.getProxy();
        }
        server.registerService("svc", Overloaded.class, service);
        Item item = new Item("ok");
        assertThat(send("save", Item.class, item).getBody().getResult()).isEqualTo("ok");
        assertThat(send("save", Object.class, item).getBody().getResult()).isEqualTo("ok");
        assertThat(send("save", String.class, "ok").getBody().getResult()).isEqualTo("text-ok");
        assertThat(send("array", Item[].class, new Item[]{item}).getBody().getResult()).isEqualTo("Item");
        assertThat(send("save", null, item).getStatusCode().value()).isEqualTo(404);
        assertThat(send("save", Item.class, List.of(item)).getStatusCode().value()).isEqualTo(400);
        if (mode.equals("jdk") || mode.equals("plainJdk")) {
            assertThat(send("hidden", Item.class, item).getStatusCode().value()).isEqualTo(404);
        }
        assertThat(calls.get()).isEqualTo(mode.equals("direct") ? 0 : 4);
    }
}
