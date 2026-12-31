package io.nebula.autoconfigure.gateway;

import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.discovery.core.ServiceInstance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayLoadBalancerAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GatewayLoadBalancerAutoConfiguration.class))
            .withBean(ServiceDiscovery.class, () -> mock(ServiceDiscovery.class));

    @Test
    void discoveryDefaultsToEnabledOnlyForAnEnabledGateway() {
        runner.run(context -> assertThat(context).doesNotHaveBean(GatewayLoadBalancerAutoConfiguration.class));
        runner.withPropertyValues("nebula.gateway.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(GatewayLoadBalancerAutoConfiguration.class));
        runner.withPropertyValues("nebula.gateway.enabled=true", "nebula.gateway.http.use-discovery=true")
                .run(context -> assertThat(context).hasSingleBean(GatewayLoadBalancerAutoConfiguration.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"nebula.gateway.enabled=false", "nebula.gateway.http.enabled=false",
            "nebula.gateway.http.use-discovery=false"})
    void honorsExplicitDisable(String disabled) {
        runner.withPropertyValues("nebula.gateway.enabled=true", "nebula.gateway.http.use-discovery=true", disabled)
                .run(context -> assertThat(context).doesNotHaveBean(GatewayLoadBalancerAutoConfiguration.class));
    }

    @Test
    void absentLoadBalancerOnlyBreaksGeneratedDynamicRoutes() {
        var gateway = runner.withConfiguration(AutoConfigurations.of(GatewayAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader(LoadBalancerClientFactory.class))
                .withBean(GatewayProperties.class, GatewayProperties::new)
                .withPropertyValues("nebula.gateway.enabled=true", "nebula.gateway.rate-limit.redis.enabled=false",
                        "nebula.gateway.http.services.orders.api-paths[0]=/orders/**");
        gateway.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("LoadBalancer")
                    .hasStackTraceContaining("orders");
        });
        gateway.withPropertyValues("nebula.gateway.http.services.orders.address=http://localhost:18080")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void refusesUnhealthyAndDisabledInstances() throws Exception {
        var discovery = mock(ServiceDiscovery.class);
        when(discovery.getInstances("orders")).thenReturn(List.of(
                ServiceInstance.builder().serviceName("orders").ip("127.0.0.1").port(8001)
                        .healthy(true).enabled(false).build(),
                ServiceInstance.builder().serviceName("orders").ip("127.0.0.1").port(8002)
                        .healthy(false).enabled(true).build(),
                ServiceInstance.builder().serviceName("orders").ip("127.0.0.1").port(8003)
                        .healthy(true).enabled(true).build()));
        var supplier = new NebulaServiceInstanceListSupplier("orders", discovery);
        assertThat(supplier.get().blockFirst()).extracting(org.springframework.cloud.client.ServiceInstance::getPort)
                .containsExactly(8003);
    }
}
