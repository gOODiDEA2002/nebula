package io.nebula.starter.gateway;

import com.sun.net.httpserver.HttpServer;
import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.discovery.core.ServiceInstance;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClient;
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClients;
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 在 Starter 自身的依赖范围内启动真实网关和回环 HTTP 后端。 */
class GatewayForwardingTest {

    @Test
    void routesViaConfiguredDiscoveryAndRespectsStaticAndCustomTargets() throws Exception {
        HttpServer backend = backend();
        int port = backend.getAddress().getPort();
        try (var gateway = startGateway(port, NebulaDiscovery.class);
             var client = HttpClient.newHttpClient()) {
            var discovery = gateway.getBean(ServiceDiscovery.class);
            var targets = new AtomicReference<>(List.of(ServiceInstance.builder()
                    .serviceName("lookup").instanceId("local").ip("127.0.0.1").port(port)
                    .enabled(true).healthy(true).build()));
            when(discovery.getInstances("lookup")).thenAnswer(invocation -> targets.get());

            assertForwarded(client, gateway, "/orders/one");
            targets.set(List.of());
            assertThat(request(client, gateway, "/orders/none").statusCode()).isEqualTo(503);
            targets.set(List.of(ServiceInstance.builder().serviceName("lookup")
                    .instanceId("restored").ip("127.0.0.1").port(port).enabled(true).healthy(true).build()));
            assertForwarded(client, gateway, "/orders/back");
            assertForwarded(client, gateway, "/direct/one");
            assertForwarded(client, gateway, "/custom/one");
            assertForwarded(client, gateway, "/manual/one");
            verify(discovery, never()).getInstances("orders");
            verify(discovery, never()).getInstances("direct");
            verify(discovery, never()).getInstances("custom");
            verify(discovery, never()).getInstances("manual");
        } finally {
            backend.stop(0);
        }
    }

    @Test
    void springCloudDiscoveryRemainsAvailableWithoutNebulaAdapter() throws Exception {
        HttpServer backend = backend();
        try (var gateway = startGateway(backend.getAddress().getPort(), NativeDiscovery.class);
             var client = HttpClient.newHttpClient()) {
            assertForwarded(client, gateway, "/orders/native");
        } finally {
            backend.stop(0);
        }
    }

    @Test
    void respectsConfigured404WithExplicitDiscovery() throws Exception {
        HttpServer backend = backend();
        try (var gateway = startGateway(backend.getAddress().getPort(), NebulaDiscovery.class,
                "nebula.gateway.http.use-discovery=true",
                "spring.cloud.gateway.server.webflux.loadbalancer.use404=true");
             var client = HttpClient.newHttpClient()) {
            ServiceDiscovery discovery = gateway.getBean(ServiceDiscovery.class);
            when(discovery.getInstances("lookup")).thenReturn(List.of());
            assertThat(request(client, gateway, "/orders/down").statusCode()).isEqualTo(404);
            verify(discovery).getInstances("lookup");
        } finally {
            backend.stop(0);
        }
    }

    @Test
    void respectsUserDefaultSupplier() throws Exception {
        HttpServer backend = backend();
        try (var gateway = startGateway(backend.getAddress().getPort(), DefaultSupplier.class);
             var client = HttpClient.newHttpClient()) {
            ServiceDiscovery discovery = gateway.getBean(ServiceDiscovery.class);
            assertForwarded(client, gateway, "/orders/global");
            verify(discovery, never()).getInstances("lookup");
        } finally {
            backend.stop(0);
        }
    }

    private ConfigurableApplicationContext startGateway(int port, Class<?> application, String... options) {
        return new SpringApplicationBuilder(application).web(WebApplicationType.REACTIVE)
                .properties(options)
                .registerShutdownHook(false)
                .run("--server.address=127.0.0.1", "--server.port=0", "--spring.main.banner-mode=off",
                        "--nebula.discovery.nacos.enabled=false", "--nebula.gateway.rate-limit.redis.enabled=false",
                        "--spring.cloud.loadbalancer.cache.enabled=false",
                        "--spring.cloud.discovery.client.simple.instances.lookup[0].uri=http://127.0.0.1:" + port,
                        "--spring.cloud.discovery.client.simple.instances.manual[0].uri=http://127.0.0.1:" + port,
                        "--nebula.gateway.http.services.orders.api-paths[0]=/orders/**",
                        "--nebula.gateway.http.services.orders.service-name=lookup",
                        "--nebula.gateway.http.services.direct.api-paths[0]=/direct/**",
                        "--nebula.gateway.http.services.direct.address=http://127.0.0.1:" + port,
                        "--nebula.gateway.http.services.custom.api-paths[0]=/custom/**",
                        "--spring.cloud.gateway.server.webflux.routes[0].id=manual-route",
                        "--spring.cloud.gateway.server.webflux.routes[0].uri=lb://manual",
                        "--spring.cloud.gateway.server.webflux.routes[0].predicates[0]=Path=/manual/**",
                        "--test.backend-port=" + port);
    }

    private HttpServer backend() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] response = ("backend:" + exchange.getRequestURI()).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        return server;
    }

    private HttpResponse<String> request(HttpClient client, ConfigurableApplicationContext gateway,
                                         String path) throws Exception {
        String port = gateway.getEnvironment().getRequiredProperty("local.server.port");
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertForwarded(HttpClient client, ConfigurableApplicationContext gateway,
                                 String path) throws Exception {
        var response = request(client, gateway, path);
        assertThat(response.statusCode()).as("%s %s", path, response.body()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("backend:" + path);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @LoadBalancerClient(name = "custom", configuration = CustomClient.class)
    static class NebulaDiscovery {
        @Bean
        ServiceDiscovery serviceDiscovery() {
            return mock(ServiceDiscovery.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class NativeDiscovery {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @LoadBalancerClients(defaultConfiguration = CustomClient.class)
    static class DefaultSupplier {
        @Bean
        ServiceDiscovery serviceDiscovery() {
            return mock(ServiceDiscovery.class);
        }
    }

    static class CustomClient {
        @Bean
        ServiceInstanceListSupplier customSupplier(Environment env) {
            String serviceId = LoadBalancerClientFactory.getName(env);
            int port = env.getRequiredProperty("test.backend-port", Integer.class);
            return new ServiceInstanceListSupplier() {
                @Override
                public String getServiceId() {
                    return serviceId;
                }

                @Override
                public Flux<List<org.springframework.cloud.client.ServiceInstance>> get() {
                    return Flux.just(List.of(new DefaultServiceInstance("local", serviceId, "127.0.0.1", port, false)));
                }
            };
        }
    }
}
