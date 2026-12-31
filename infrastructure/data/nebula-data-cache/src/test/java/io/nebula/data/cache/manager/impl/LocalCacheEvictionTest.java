package io.nebula.data.cache.manager.impl;

import io.nebula.data.cache.manager.MultiLevelCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager.EvictionPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(20)
class LocalCacheEvictionTest {
    private LocalCacheManager cache;

    private void create(int capacity, EvictionPolicy policy) {
        cache = LocalCacheManager.builder().maximumSize(capacity).evictionPolicy(policy)
                .cleanupInterval(Duration.ofHours(1)).build();
    }

    @AfterEach
    void close() {
        if (cache != null) cache.destroy();
    }

    @ParameterizedTest
    @EnumSource(EvictionPolicy.class)
    void evictsOneEntryAndUsesTheConfiguredOrder(EvictionPolicy policy) {
        create(32, policy);
        for (int i = 0; i < 32; i++) cache.set("k" + i, i);
        // k0 高频，k1 最久没有读，k2 和之后的键同频。FIFO 不因读取变序。
        for (int i = 0; i < 3; i++) cache.get("k1", Integer.class);
        for (int i = 0; i < 4; i++) cache.get("k0", Integer.class);
        for (int i = 2; i < 32; i++) cache.get("k" + i, Integer.class);
        cache.set("new", 42);
        int removed = switch (policy) {
            case LRU -> 1;
            case FIFO -> 0;
            case LFU -> 2;
        };
        assertThat(cache.getStats().getSize()).isEqualTo(32);
        assertThat(cache.getStats().getEvictionCount()).isOne();
        assertThat(cache.exists("k" + removed)).isFalse();
        assertThat(cache.get("new", Integer.class)).contains(42);
    }

    @Test
    void lruMatchesSequentialReferenceAcrossResizesOverwritesAndDeletes() {
        create(257, EvictionPolicy.LRU);
        var expected = new LinkedHashMap<String, Integer>(16, .75f, true);
        var rng = new Random(42);
        int evictions = 0;
        for (int i = 0; i < 20_000; i++) {
            String key = "k-" + rng.nextInt(1024);
            switch (rng.nextInt(5)) {
                case 0 -> assertThat(cache.delete(key)).isEqualTo(expected.remove(key) != null);
                case 1, 2 -> assertThat(cache.get(key, Integer.class).orElse(null)).isEqualTo(expected.get(key));
                default -> {
                    expected.put(key, i);
                    cache.set(key, i);
                    if (expected.size() > 257) {
                        expected.pollFirstEntry();
                        evictions++;
                    }
                }
            }
        }
        assertThat(cache.keys("*")).isEqualTo(expected.keySet());
        assertThat(cache.getStats().getEvictionCount()).isEqualTo(evictions);
    }

    @Test
    void nonOverlappingReadsFromDifferentThreadsHaveOneGlobalEvictionOrder() throws Exception {
        int size = 513;
        create(size, EvictionPolicy.LRU);
        var order = new ArrayList<Integer>();
        for (int i = 0; i < size; i++) {
            cache.set("old-" + i, i);
            order.add(i);
        }
        java.util.Collections.shuffle(order, new Random(42));
        // 等每次读取返回后再交给下一线程，覆盖所有组的候选都已过时的情况。
        try (var readers = Executors.newFixedThreadPool(16)) {
            for (int key : order) {
                assertThat(readers.submit(() -> cache.get("old-" + key, Integer.class)).get()).contains(key);
            }
        }
        for (int i = 0; i < size; i++) {
            cache.set("new-" + i, i);
            assertThat(cache.exists("old-" + order.get(i))).isFalse();
        }
        assertThat(cache.getStats().getEvictionCount()).isEqualTo(size);
    }

    @ParameterizedTest
    @EnumSource(EvictionPolicy.class)
    void oneSlotOverwriteExpireDeleteAndClear(EvictionPolicy policy) {
        create(1, policy);
        cache.set("a", 0);
        cache.set("a", 1);
        assertThat(cache.get("a", Integer.class)).contains(1);
        assertThat(cache.getStats().getEvictionCount()).isZero();
        assertThat(cache.persist("a")).isTrue();
        assertThat(cache.getExpire("a")).isNegative();
        assertThat(cache.expire("a", Duration.ofMinutes(1))).isTrue();
        assertThat(cache.getExpire("a")).isPositive();
        cache.set("b", 2);
        assertThat(cache.exists("a")).isFalse();
        assertThat(cache.expire("b", Duration.ofSeconds(-1))).isTrue();
        assertThat(cache.get("b", Integer.class)).isEmpty();
        cache.set("new", 3);
        assertThat(cache.delete(List.of("b","new"))).isEqualTo(1);
        cache.set("again", 4);
        cache.clear();
        cache.set("after", 5);
        assertThat(cache.getStats().getEvictionCount()).isZero();
        assertThat(cache.keys("*")).containsExactly("after");
    }

    @ParameterizedTest
    @EnumSource(EvictionPolicy.class)
    void concurrentUpdatesNeverExceedCapacityOrLoseTheEvictionIndex(EvictionPolicy policy) throws Exception {
        create(128, policy);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> writes = new ArrayList<>();
            for (int thread = 0; thread < 8; thread++) {
                int id = thread;
                writes.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 2_000; i++) {
                        String key = "k" + ((i * 17 + 13 * id) % 1024);
                        cache.set(key, i);
                        cache.get("k" + (i % 1024), Integer.class);
                        if (i % 10 == 0) cache.delete("k" + ((i + 7) % 1024));
                        if (cache.getStats().getSize() > 128) throw new AssertionError("超过容量");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var write : writes) write.get();
        }
        cache.delete(cache.keys("*"));
        for (int i = 0; i < 129; i++) cache.set("final" + i, i);
        assertThat(cache.keys("*")).hasSize(128).doesNotContain("final0");
    }

    @Test
    void periodicExpiryAndMultiLevelWriteBackRetainTheNewValue() {
        cache = LocalCacheManager.builder().maximumSize(2).cleanupInterval(Duration.ofMillis(5)).build();
        cache.set("expired", "old", Duration.ofSeconds(-1));
        await().until(() -> cache.getStats().getSize() == 0);
        cache.set("live", "new");
        cache.set("second", "value");
        cache.set("third", "value");
        assertThat(cache.keys("*")).containsExactlyInAnyOrder("second", "third");
        var remote = mock(DefaultCacheManager.class);
        when(remote.getWithTtl("live", String.class))
                .thenReturn(new DefaultCacheManager.Snapshot<>(Optional.of("from L2"), 30_000));
        var multi = new MultiLevelCacheManager(cache, remote);
        assertThat(multi.get("live", String.class)).contains("from L2");
        assertThat(cache.get("live", String.class)).contains("from L2");
        assertThat(cache.getStats().getSize()).isEqualTo(2);
    }
}
