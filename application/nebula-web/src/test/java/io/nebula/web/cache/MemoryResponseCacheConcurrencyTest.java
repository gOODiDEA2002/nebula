package io.nebula.web.cache;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;

class MemoryResponseCacheConcurrencyTest {
    @Test
    void concurrentPutsCannotExceedCapacityOrDriftFromReportedSize() throws Exception {
        var cache = new MemoryResponseCache(1000);
        var peak = new AtomicInteger();
        var barrier = new CyclicBarrier(16);
        try (var pool = Executors.newFixedThreadPool(16)) {
            var tasks = new ArrayList<Future<?>>();
            for (int i = 0; i < 16; i++) {
                int worker = i;
                tasks.add(pool.submit(() -> {
                    for (int j = 0; j < 400; j++) {
                        barrier.await(10, TimeUnit.SECONDS);
                        cache.put(Integer.toString(worker + j * 16), new CachedResponse(), 300);
                        peak.accumulateAndGet(cache.getStats().getActualEntries(), Math::max);
                    }
                    return null;
                }));
            }
            for (var task : tasks) task.get(30, TimeUnit.SECONDS);
            int count = 0;
            for (int i = 0; i < 6400; i++) {
                if (cache.get(Integer.toString(i)) != null) count++;
            }
            assertThat(peak.get()).isEqualTo(1000);
            assertThat(count).isEqualTo(1000).isEqualTo(cache.size());
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void capacityZeroSkipsStorageAndNegativeIsInvalid() {
        var cache = new MemoryResponseCache(0);
        try {
            cache.put("key", new CachedResponse(), 30);
            assertThat(cache.size()).isZero();
        } finally {
            cache.shutdown();
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new MemoryResponseCache(-1));
    }

    @Test
    void writesMoveToTailButReadsDoNotAndExactDeadlineExpires() {
        var now = new AtomicLong();
        var cache = new MemoryResponseCache(2, now::get);
        try {
            cache.put("one", new CachedResponse(), 1);
            cache.put("two", new CachedResponse(), 1);
            var updated = new CachedResponse();
            cache.put("one", updated, 2);
            assertThat(cache.get("two")).isNotNull();
            cache.put("three", new CachedResponse(), 1);
            assertThat(cache.get("two")).isNull();
            now.set(999);
            assertThat(cache.exists("three")).isTrue();
            now.set(1000);
            assertThat(cache.exists("three")).isFalse();
            assertThat(cache.get("three")).isNull();
            assertThat(cache.get("one")).isSameAs(updated);
            now.set(2000);
            cache.cleanupExpired();
            assertThat(cache.size()).isZero();
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void cleanupAndReadersCannotRemoveFreshReplacement() throws Exception {
        var now = new AtomicLong();
        var cache = new MemoryResponseCache(4, now::get);
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 100; i++) {
                cache.clear();
                cache.put("key", new CachedResponse(), 1);
                now.addAndGet(1000);
                var replacement = new CachedResponse();
                var barrier = new CyclicBarrier(3);
                var cleanup = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    cache.cleanupExpired();
                    return null;
                });
                var read = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return cache.get("key");
                });
                var write = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    cache.put("key", replacement, 10);
                    return null;
                });
                cleanup.get();
                write.get();
                assertThat(read.get()).isIn(null, replacement);
                assertThat(cache.get("key")).isSameAs(replacement);
                assertThat(cache.getStats().getCurrentSize()).isOne();
            }
        } finally {
            cache.shutdown();
        }
    }
}
