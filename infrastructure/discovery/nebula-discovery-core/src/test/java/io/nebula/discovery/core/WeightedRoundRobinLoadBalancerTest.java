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

    @Test
    void flappingMemberDoesNotResetStablePeers() {
        var nodes = pool("orders", "green", 1, 1, 1);
        for (int changing : new int[]{2, 0, 1}) {
            var strategy = new WeightedRoundRobinLoadBalancer();
            var counts = new int[3];
            for (int i = 0; i < 600; i++) {
                nodes.get(changing).setHealthy(i % 2 == 0);
                var winner = strategy.choose(nodes);
                assertThat(winner.isAvailable()).isTrue();
                counts[nodes.indexOf(winner)]++;
            }
            nodes.get(changing).setHealthy(true);
            if (changing == 2) assertThat(counts).containsExactly(300, 200, 100);
            for (int i = 0; i < 3; i++) {
                if (i != changing) assertThat(counts[i]).isPositive();
            }
        }
    }

    @Test
    void removalOfHeavyNodeBoundsHistoricalScores() {
        var nodes = pool("orders", "green", 1000, 2, 1);
        for (int i = 0; i < 160; i++) balancer.choose(nodes);
        nodes.getFirst().setHealthy(false);
        long hits = IntStream.range(0, 60).filter(i -> balancer.choose(nodes) == nodes.getLast()).count();
        assertThat(hits).isBetween(19L, 21L);
    }

    @Test
    void separatesAnonymousPoolsEvenWhenInterleaved() {
        for (String service : new String[]{null, "  "}) {
            var left = pool(service, "shared", 1, 1);
            var right = pool(service, "shared", 1, 1);
            right.forEach(node -> node.setPort(node.getPort() + 100));
            for (var nodes : List.of(left, right)) {
                assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
            }
            for (var nodes : List.of(left, right)) {
                assertThat(balancer.choose(nodes.reversed())).isSameAs(nodes.getLast());
            }
            long first = 0, second = 0;
            for (int i = 0; i < 600; i++) {
                if (balancer.choose(left) == left.getFirst()) first++;
                if (balancer.choose(right) == right.getFirst()) second++;
            }
            assertThat(first).isEqualTo(300);
            assertThat(second).isEqualTo(300);
        }
    }

    @Test
    void evictsColdPoolsWithoutResettingHotProgress() throws Exception {
        var draws = new java.util.concurrent.atomic.AtomicInteger();
        var balancer = new WeightedRoundRobinLoadBalancer() {
            @Override long ticket(long total) {
                draws.incrementAndGet();
                return 1;
            }
        };
        var field = WeightedRoundRobinLoadBalancer.class.getDeclaredField("rounds");
        field.setAccessible(true);
        var cold = pool("cold", "g", 1, 1);
        balancer.choose(cold);
        var hot = pool("hot", "g", 1, 1);
        for (int i = 0; i < 10_000; i++) {
            assertThat(balancer.choose(hot)).isSameAs(hot.get(i % 2));
            balancer.choose(pool("cold-" + i, "g", 1, 1));
        }
        assertThat((java.util.Map<?, ?>) field.get(balancer)).hasSize(1024);
        int before = draws.get();
        assertThat(balancer.choose(cold)).isSameAs(cold.getLast());
        assertThat(draws.get()).isEqualTo(before + 1);
        assertThat(balancer.choose(cold)).isSameAs(cold.getFirst());
        assertThat(draws.get()).isEqualTo(before + 1);
        IntStream.range(0, 10_000).parallel().forEach(i -> balancer.choose(pool("parallel-" + i, "g", 1, 1)));
        assertThat((java.util.Map<?, ?>) field.get(balancer)).hasSize(1024);
    }

    @Test
    void overflowSelectsByWeightAndCarriesTheActualDebit() {
        var draw = new java.util.concurrent.atomic.AtomicLong();
        var strategy = new WeightedRoundRobinLoadBalancer() {
            @Override long ticket(long total) {
                assertThat(total).isEqualTo(4);
                return draw.getAndIncrement();
            }
        };
        for (int i = 0; i < 1024; i++) strategy.choose(pool("warm-" + i, "g", 1, 3));
        for (int i = 0; i < 4; i++) {
            var nodes = pool("draw-" + i, "g", 1, 3);
            assertThat(strategy.choose(nodes)).isSameAs(nodes.get(i == 0 ? 0 : 1));
            assertThat(strategy.choose(nodes)).isSameAs(nodes.get(i == 0 ? 1 : 0));
        }
        assertThat(draw.get()).isEqualTo(4);
    }
}
