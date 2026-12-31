package io.nebula.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.RouteDefinition;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GatewayRoutesAutoConfiguration 路由生成测试
 */
class GatewayRoutesAutoConfigurationTest {

    @Test
    void discoveryEnabled_generatesLbUri() {
        GatewayProperties nebulaProp = new GatewayProperties();
        GatewayProperties.HttpProxyConfig httpConfig = nebulaProp.getHttp();
        httpConfig.setEnabled(true);
        httpConfig.setUseDiscovery(true);

        GatewayProperties.HttpServiceConfig svc = new GatewayProperties.HttpServiceConfig();
        svc.setApiPaths(List.of("/api/users/**"));
        httpConfig.getServices().put("user-service", svc);

        org.springframework.cloud.gateway.config.GatewayProperties springProp =
                new org.springframework.cloud.gateway.config.GatewayProperties();

        GatewayRoutesAutoConfiguration config = new GatewayRoutesAutoConfiguration(nebulaProp, springProp);
        config.configureRoutes();

        assertEquals(1, springProp.getRoutes().size());
        RouteDefinition route = springProp.getRoutes().get(0);
        assertEquals("lb://user-service", route.getUri().toString());
        assertEquals("nebula-http-user-service", route.getId());
    }

    @Test
    void staticAddress_usedDirectly() {
        GatewayProperties nebulaProp = new GatewayProperties();
        GatewayProperties.HttpProxyConfig httpConfig = nebulaProp.getHttp();
        httpConfig.setEnabled(true);
        httpConfig.setUseDiscovery(true);

        GatewayProperties.HttpServiceConfig svc = new GatewayProperties.HttpServiceConfig();
        svc.setAddress("http://10.0.0.5:8080");
        svc.setApiPaths(List.of("/api/orders/**"));
        httpConfig.getServices().put("order-service", svc);

        org.springframework.cloud.gateway.config.GatewayProperties springProp =
                new org.springframework.cloud.gateway.config.GatewayProperties();

        GatewayRoutesAutoConfiguration config = new GatewayRoutesAutoConfiguration(nebulaProp, springProp);
        config.configureRoutes();

        assertEquals(1, springProp.getRoutes().size());
        assertEquals("http://10.0.0.5:8080", springProp.getRoutes().get(0).getUri().toString());
    }

    @Test
    void customServiceName_usedInLbUri() {
        GatewayProperties nebulaProp = new GatewayProperties();
        GatewayProperties.HttpProxyConfig httpConfig = nebulaProp.getHttp();
        httpConfig.setEnabled(true);
        httpConfig.setUseDiscovery(true);

        GatewayProperties.HttpServiceConfig svc = new GatewayProperties.HttpServiceConfig();
        svc.setServiceName("custom-svc-name");
        svc.setApiPaths(List.of("/api/v2/**"));
        httpConfig.getServices().put("shortkey", svc);

        org.springframework.cloud.gateway.config.GatewayProperties springProp =
                new org.springframework.cloud.gateway.config.GatewayProperties();

        GatewayRoutesAutoConfiguration config = new GatewayRoutesAutoConfiguration(nebulaProp, springProp);
        config.configureRoutes();

        assertEquals("lb://custom-svc-name", springProp.getRoutes().get(0).getUri().toString());
        assertEquals(java.util.Set.of("custom-svc-name"), config.getDiscoveryServiceIds());
    }

    @Test
    void disabledDiscoveryRejectsUnresolvedServicesButSkipsDisabledAndShadowedRoutes() {
        GatewayProperties nebula = new GatewayProperties();
        var http = nebula.getHttp();
        http.setUseDiscovery(false);
        var service = new GatewayProperties.HttpServiceConfig();
        service.setApiPaths(List.of("/api/**"));
        service.setAddress("  ");
        http.getServices().put("orders", service);
        var spring = new org.springframework.cloud.gateway.config.GatewayProperties();
        var config = new GatewayRoutesAutoConfiguration(nebula, spring);
        service.setEnabled(false);
        config.configureRoutes();
        assertTrue(spring.getRoutes().isEmpty());
        service.setEnabled(true);
        var exception = assertThrows(IllegalStateException.class, config::configureRoutes);
        assertTrue(exception.getMessage().contains("orders"));
        assertTrue(exception.getMessage().contains("address"));
        assertTrue(spring.getRoutes().isEmpty());

        var override = new GatewayProperties.RouteDefinition();
        override.setId("nebula-http-orders");
        override.setUri("lb://manual");
        override.setPaths(List.of("/manual/**"));
        nebula.getRoutes().getDefinitions().add(override);
        config.configureRoutes();
        assertEquals(1, spring.getRoutes().size());
        assertEquals("lb://manual", spring.getRoutes().getFirst().getUri().toString());
        assertTrue(config.getDiscoveryServiceIds().isEmpty());
    }

    @Test
    void springRouteIdTakesPriorityEvenWhenTheGeneratedTargetWouldBeInvalid() {
        GatewayProperties nebula = new GatewayProperties();
        nebula.getHttp().setUseDiscovery(false);
        var service = new GatewayProperties.HttpServiceConfig();
        service.setApiPaths(List.of("/gone/**"));
        nebula.getHttp().getServices().put("users", service);
        var spring = new org.springframework.cloud.gateway.config.GatewayProperties();
        var manual = new RouteDefinition();
        manual.setId("nebula-http-users");
        manual.setUri(java.net.URI.create("lb://existing"));
        spring.getRoutes().add(manual);
        new GatewayRoutesAutoConfiguration(nebula, spring).configureRoutes();
        assertEquals(List.of(manual), spring.getRoutes());
    }
}
