package io.nebula.autoconfigure.rpc;

import io.nebula.discovery.core.LoadBalanceStrategy;
import io.nebula.discovery.core.LoadBalancer;
import io.nebula.discovery.core.LoadBalancerFactory;
import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.discovery.core.ServiceDiscoveryException;
import io.nebula.discovery.core.ServiceInstance;
import io.nebula.rpc.core.client.RpcClient;
import io.nebula.rpc.core.discovery.ServiceDiscoveryRpcClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证负载均衡策略配置值到枚举的映射。
 * 修复前 {@code valueOf("WEIGHTED")}(配置 weighted 时)会抛 IllegalArgumentException 导致启动崩溃。
 */
class RpcLoadBalanceStrategyTest {

    private final RpcDiscoveryAutoConfiguration config = new RpcDiscoveryAutoConfiguration();

    @Test
    void weightedAliasMapsToWeightedRandomWithoutCrash() {
        assertThatCode(() -> config.resolveStrategy("weighted")).doesNotThrowAnyException();
        assertThat(config.resolveStrategy("weighted")).isEqualTo(LoadBalanceStrategy.WEIGHTED_RANDOM);
    }

    @Test
    void mapsAllSupportedValues() {
        assertThat(config.resolveStrategy("round_robin")).isEqualTo(LoadBalanceStrategy.ROUND_ROBIN);
        assertThat(config.resolveStrategy("random")).isEqualTo(LoadBalanceStrategy.RANDOM);
        assertThat(config.resolveStrategy("WEIGHTED_RANDOM")).isEqualTo(LoadBalanceStrategy.WEIGHTED_RANDOM);
        assertThat(config.resolveStrategy("weighted_round_robin")).isEqualTo(LoadBalanceStrategy.WEIGHTED_ROUND_ROBIN);
    }

    @Test
    void unknownOrBlankFallsBackToRoundRobin() {
        assertThat(config.resolveStrategy("bogus")).isEqualTo(LoadBalanceStrategy.ROUND_ROBIN);
        assertThat(config.resolveStrategy("")).isEqualTo(LoadBalanceStrategy.ROUND_ROBIN);
        assertThat(config.resolveStrategy(null)).isEqualTo(LoadBalanceStrategy.ROUND_ROBIN);
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RpcDiscoveryAutoConfiguration.class))
            .withPropertyValues("nebula.rpc.discovery.enabled=true")
            .withBean(ServiceDiscovery.class, () -> mock(ServiceDiscovery.class))
            .withBean(RpcClient.class, () -> mock(RpcClient.class));

    @ParameterizedTest
    @CsvSource({", ROUND_ROBIN", "round_robin, ROUND_ROBIN", "random, RANDOM",
            "weighted, WEIGHTED_RANDOM", "weighted_random, WEIGHTED_RANDOM",
            "weighted_round_robin, WEIGHTED_ROUND_ROBIN"})
    void createsConfiguredBalancer(String value, LoadBalanceStrategy strategy) {
        var contextRunner = value == null ? runner
                : runner.withPropertyValues("nebula.rpc.discovery.load-balance-strategy=" + value);
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(LoadBalancer.class);
            assertThat(context.getBean(LoadBalancer.class)).isSameAs(LoadBalancerFactory.getLoadBalancer(strategy));
        });
    }

    @Test
    void discoveryFallbackKeepsEachServicesRoundRobinPosition() throws Exception {
        ServiceDiscovery discovery = mock(ServiceDiscovery.class);
        List<String> names = List.of("fallback-orders", "fallback-invoices");
        for (String name : names) {
            List<ServiceInstance> nodes = List.of(node(name, 8101), node(name, 8102));
            when(discovery.getInstances(name, true)).thenReturn(nodes)
                    .thenThrow(new ServiceDiscoveryException("discovery offline"))
                    .thenReturn(nodes);
        }
        var client = new ServiceDiscoveryRpcClient(discovery, LoadBalanceStrategy.ROUND_ROBIN,
                mock(RpcClient.class), null);
        try {
            for (int port : List.of(8101, 8102, 8101)) {
                for (String name : names) {
                    assertThat(client.getServiceAddress(name)).isEqualTo("127.0.0.1:" + port);
                }
            }
        } finally {
            client.close();
        }
    }

    private static ServiceInstance node(String name, int port) {
        return ServiceInstance.builder().serviceName(name).groupName("blue")
                .ip("127.0.0.1").port(port).healthy(true).enabled(true).build();
    }

    @Test
    void userBalancerTakesPrecedence() {
        LoadBalancer custom = instances -> null;
        runner.withPropertyValues("nebula.rpc.discovery.load-balance-strategy=weighted_round_robin")
                .withBean(LoadBalancer.class, () -> custom)
                .run(context -> assertThat(context.getBean(LoadBalancer.class)).isSameAs(custom));
    }
}
