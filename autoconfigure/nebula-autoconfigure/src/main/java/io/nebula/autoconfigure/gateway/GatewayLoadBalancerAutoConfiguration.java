package io.nebula.autoconfigure.gateway;

import io.nebula.autoconfigure.discovery.NacosDiscoveryAutoConfiguration;
import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.gateway.config.GatewayRoutesAutoConfiguration;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification;
import org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration;
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Fallback;
import org.springframework.core.env.Environment;

/** 只为网关生成的动态路由接入 Nebula 服务发现。 */
@AutoConfiguration(after = {NacosDiscoveryAutoConfiguration.class, GatewayAutoConfiguration.class,
        LoadBalancerAutoConfiguration.class})
@ConditionalOnClass({ServiceInstanceListSupplier.class, ServiceDiscovery.class, GatewayRoutesAutoConfiguration.class})
@ConditionalOnBean(ServiceDiscovery.class)
@ConditionalOnProperty(prefix = "nebula.gateway", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "nebula.gateway.http", name = {"enabled", "use-discovery"},
        havingValue = "true", matchIfMissing = true)
public class GatewayLoadBalancerAutoConfiguration {

    @Bean
    @ConditionalOnBean({LoadBalancerClientFactory.class, GatewayRoutesAutoConfiguration.class})
    InitializingBean nebulaGatewayLoadBalancerClients(LoadBalancerClientFactory factory,
                                                       GatewayRoutesAutoConfiguration routes) {
        return () -> {
            // 用户通过 @LoadBalancerClient 指定的服务配置优先，其他服务仍由 Spring Cloud 自行解析。
            var clients = routes.getDiscoveryServiceIds().stream()
                    .filter(id -> !factory.getConfigurations().containsKey(id))
                    .map(id -> new LoadBalancerClientSpecification(id,
                            new Class<?>[]{GatewayLoadBalancerConfiguration.class}))
                    .toList();
            factory.setConfigurations(clients);
        };
    }
}

/** 由 Spring Cloud 在对应服务的子上下文中加载。 */
class GatewayLoadBalancerConfiguration {

    @Bean
    // 用户的全局默认配置可能晚于按服务配置注册，此时仍让用户的供应器优先。
    @Fallback
    @ConditionalOnMissingBean(ServiceInstanceListSupplier.class)
    ServiceInstanceListSupplier nebulaServiceInstanceListSupplier(Environment environment,
                                                                   ServiceDiscovery discovery) {
        return new NebulaServiceInstanceListSupplier(LoadBalancerClientFactory.getName(environment), discovery);
    }
}
