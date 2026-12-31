package io.nebula.discovery.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class RoundRobinIsolationTest {
    private final LoadBalancer balancer = LoadBalancerFactory.createLoadBalancer(LoadBalanceStrategy.ROUND_ROBIN);

    private static List<ServiceInstance> pool(String service, String group, int first) {
        return IntStream.range(first, first + 2).mapToObj(port -> ServiceInstance.builder()
                .serviceName(service).groupName(group).ip("127.0.0.1").port(port)
                .enabled(true).healthy(true).build()).toList();
    }

    @Test
    void alternatesServicesAndGroupsWithoutSharingProgress() {
        var orders = pool("orders", "prod", 8000);
        for (var other : List.of(pool("users", "prod", 8000), pool("orders", "qa", 8000))) {
            for (int i = 0; i < 100; i++) {
                assertThat(balancer.choose(orders)).isSameAs(orders.get(i % 2));
                assertThat(balancer.choose(other)).isSameAs(other.get(i % 2));
            }
        }
    }

    @Test
    void anonymousIdentityIsIndependentOfOrdering() {
        var a = pool(null, null, 8000);
        var b = pool(null, null, 9000);
        assertThat(balancer.choose(a)).isSameAs(a.getFirst());
        assertThat(balancer.choose(b)).isSameAs(b.getFirst());
        assertThat(balancer.choose(a.reversed())).isSameAs(a.getFirst());
        assertThat(balancer.choose(b)).isSameAs(b.getLast());
    }

    @Test
    void handlesChangingAvailabilityAndDoesNotAdvanceWhenEmpty() {
        var nodes = pool("orders", "prod", 8000);
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getFirst());
        nodes.getFirst().setHealthy(false);
        nodes.getLast().setEnabled(false);
        assertThat(balancer.choose(nodes)).isNull();
        nodes.getFirst().setHealthy(true);
        nodes.getLast().setEnabled(true);
        assertThat(balancer.choose(nodes)).isSameAs(nodes.getLast());
        assertThat(balancer.choose(List.of(nodes.getLast()))).isSameAs(nodes.getLast());
        assertThat(balancer.choose(nodes)).isIn(nodes);
    }

    @Test
    void concurrentSelectionsStayBalanced() throws Exception {
        var nodes = pool("service", "group", 8000);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = IntStream.range(0, 1000).mapToObj(i -> pool.submit(() -> {
                start.await();
                return balancer.choose(nodes);
            })).toList();
            start.countDown();
            int selected = 0;
            for (var result : results) {
                if (result.get() == nodes.getFirst()) selected++;
            }
            assertThat(selected).isEqualTo(500);
        }
    }

    @Test
    void evictsTheLeastRecentlyUsedCursorAfter1024Groups() {
        var hot = pool("s0", "prod", 8000);
        var stale = pool("s1", "prod", 8000);
        for (int i = 0; i < 1024; i++) balancer.choose(pool("s" + i, "prod", 8000));
        assertThat(balancer.choose(hot)).isSameAs(hot.getLast());
        assertThat(balancer.choose(hot)).isSameAs(hot.getFirst());
        balancer.choose(pool("new", "prod", 8000));
        assertThat(balancer.choose(hot)).isSameAs(hot.getLast());
        assertThat(balancer.choose(stale)).isSameAs(stale.getFirst());
    }
}
