package io.nebula.discovery.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static io.nebula.discovery.core.LoadBalanceStrategy.WEIGHTED_ROUND_ROBIN;
import static org.assertj.core.api.Assertions.assertThat;

class WeightedRoundRobinLoadBalancerTest {
    private final LoadBalancer balancer = LoadBalancerFactory.createLoadBalancer(WEIGHTED_ROUND_ROBIN);

    @Test
    void createsIndependentInstancesAndRespectsRegistryOverride() {
        var registered = LoadBalancerFactory.getLoadBalancer(WEIGHTED_ROUND_ROBIN);
        assertThat(registered).isNotSameAs(balancer);
        assertThat(LoadBalancerFactory.isSupported(WEIGHTED_ROUND_ROBIN)).isTrue();
        assertThat(LoadBalancerFactory.getSupportedStrategies()).contains(WEIGHTED_ROUND_ROBIN)
                .doesNotContain(LoadBalanceStrategy.LEAST_ACTIVE, LoadBalanceStrategy.CONSISTENT_HASH,
                        LoadBalanceStrategy.FASTEST_RESPONSE);
        LoadBalancer custom = instances -> null;
        try {
            LoadBalancerFactory.registerLoadBalancer(WEIGHTED_ROUND_ROBIN, custom);
            assertThat(LoadBalancerFactory.getLoadBalancer(WEIGHTED_ROUND_ROBIN)).isSameAs(custom);
            assertThat(LoadBalancerFactory.createLoadBalancer(WEIGHTED_ROUND_ROBIN))
                    .isInstanceOf(WeightedRoundRobinLoadBalancer.class);
        } finally {
            LoadBalancerFactory.registerLoadBalancer(WEIGHTED_ROUND_ROBIN, registered);
        }
    }

    @Test
    void preservesDistributionUnderConcurrentCalls() throws Exception {
        var nodes = pool("alpha", "blue", 5, 3, 2);
        var ready = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(8)) {
            List<Future<ServiceInstance>> results = IntStream.range(0, 1000)
                    .mapToObj(i -> workers.submit(() -> {
                        ready.await();
                        return balancer.choose(nodes);
                    })).toList();
            ready.countDown();
            var counts = new int[3];
            for (var result : results) {
                counts[nodes.indexOf(result.get())]++;
            }
            assertThat(counts).containsExactly(500, 300, 200);
        }
    }

    @Test
    void isolatesProgressForDifferentServiceAndGroupWithIdenticalEndpoints() {
        var a = pool("orders", "blue", 5, 3, 2);
        var b = pool("users", "blue", 5, 3, 2);
        var c = pool("orders", "green", 5, 3, 2);
        var counts = new int[3];
        for (int i = 0; i < 100; i++) {
            int index = a.indexOf(balancer.choose(a));
            counts[index]++;
            assertThat(balancer.choose(b)).isSameAs(b.get(index));
            assertThat(balancer.choose(c)).isSameAs(c.get(index));
        }
        assertThat(counts).containsExactly(50, 30, 20);
    }

    @Test
    void retiredAndDisabledInstancesLoseTheirPreviousCredit() {
        var nodes = pool("orders", "blue", 1, 1);
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
        assertThat(balancer.choose(List.of(nodes.getFirst()))).isSameAs(nodes.getFirst());
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
        nodes.getLast().setEnabled(false);
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
        nodes.getLast().setEnabled(true);
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
        nodes.getFirst().setHealthy(false);
        nodes.getLast().setEnabled(false);
        assertThat(balancer.choose(nodes)).isNull();
        assertThat(balancer.choose(List.of())).isNull();
        assertThat(balancer.choose(null)).isNull();
    }

    @Test
    void differentiatesTwoInstanceIdsAtOneAddressAndKeepsIntegerWeightRules() {
        var nodes = pool("orders", "blue", 0, 1.9);
        nodes.getLast().setPort(nodes.getFirst().getPort());
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getLast());
    }

    private List<ServiceInstance> pool(String name, String group, double... weights) {
        return IntStream.range(0, weights.length)
                .mapToObj(i -> ServiceInstance.builder().serviceName(name).groupName(group)
                        .instanceId("node-" + i).ip("127.0.0.1").port(9000 + i)
                        .weight(weights[i]).healthy(true).enabled(true).build())
                .toList();
    }
}
