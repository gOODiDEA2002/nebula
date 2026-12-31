package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.RedisTemplate;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CacheCompatibilityTest {
    private final LocalCacheManager local = new LocalCacheManager();
    private final LocalCacheManager remote = new LocalCacheManager();
    private final MultiLevelCacheConfig config = MultiLevelCacheConfig.readOnlyConfig();
    private final MultiLevelCacheManager cache = new MultiLevelCacheManager(local, remote, config);

    @AfterEach
    void close() {
        local.destroy();
        remote.destroy();
    }

    @Test
    void opaqueProxyPreservesLegacyAsyncDispatch() {
        var invoked = new AtomicInteger();
        var proxy = (CacheManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CacheManager.class, AsyncTtlCache.class}, (instance, method, args) -> {
                    if (method.getName().equals("getName")) return "proxy";
                    assertThat(method.getName()).isEqualTo("setAsync");
                    assertThat(args).containsExactly("k", "new");
                    invoked.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                });
        new MultiLevelCacheManager(local, proxy).setAsync("k", "new").join();
        assertThat(invoked).hasValue(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisDeleteHonoursVetoInsteadOfCallingRedisDirectly() {
        RedisTemplate<String, Object> template = mock(RedisTemplate.class);
        var calls = new AtomicInteger();
        var backend = new DefaultCacheManager(template) {
            @Override public boolean delete(String key) {
                calls.incrementAndGet();
                return false;
            }
        };
        local.set("k", "old");
        assertThat(new MultiLevelCacheManager(local, backend).delete("k")).isFalse();
        assertThat(calls).hasValue(1);
        verifyNoInteractions(template);
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    void mostSpecificAsyncOverrideChoosesTheWritePolicy() {
        class TtlWriter extends DefaultCacheManager {
            TtlWriter() { super(new RedisTemplate<>()); }
            @Override public CompletableFuture<Void> setAsync(String key, Object value, Duration ttl) {
                return CompletableFuture.failedFuture(new IllegalStateException("ttl"));
            }
        }
        class Legacy extends TtlWriter {
            @Override public CompletableFuture<Void> setAsync(String key, Object value) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("legacy"));
            }
        }
        var wrapped = new MultiLevelCacheManager(local, new Legacy() {});
        assertThatThrownBy(() -> wrapped.setAsync("k", "v").join()).hasCauseInstanceOf(IllegalArgumentException.class);
        var both = new Legacy() {
            @Override public CompletableFuture<Void> setAsync(String key, Object value) {
                return super.setAsync(key, value);
            }
            @Override public CompletableFuture<Void> setAsync(String key, Object value, Duration ttl) {
                return super.setAsync(key, value, ttl);
            }
        };
        assertThatThrownBy(() -> new MultiLevelCacheManager(local, both).setAsync("k", "v").join())
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "bulk", "deleteAsync", "set", "setAsync", "expire", "persist",
            "clear", "clearL1", "remoteEvict", "remoteClear", "counterFailure", "localExpire", "localPersist"})
    void readOnlyLocalCopiesStillExpireOnMutation(String action) {
        config.setNullCachingEnabled(true);
        local.set("k", MultiLevelCacheManager.NULL_SENTINEL);
        remote.set("k", "old");
        config.setL2WriteEnabled(!action.startsWith("local"));
        switch (action) {
            case "delete" -> assertThat(cache.delete("k")).isTrue();
            case "bulk" -> assertThat(cache.delete(List.of("k", "absent"))).isOne();
            case "deleteAsync" -> assertThat(cache.deleteAsync("k").join()).isTrue();
            case "set" -> cache.set("k", "new");
            case "setAsync" -> cache.setAsync("k", "new").join();
            case "expire" -> cache.expire("k", Duration.ofMinutes(1));
            case "persist" -> cache.persist("k");
            case "clear" -> cache.clear();
            case "clearL1" -> cache.clearL1();
            case "remoteEvict" -> cache.onRemoteEvict("k");
            case "remoteClear" -> cache.onRemoteClear();
            case "counterFailure" -> assertThatThrownBy(() -> cache.increment("k"))
                    .isInstanceOf(UnsupportedOperationException.class);
            case "localExpire" -> assertThat(cache.expire("k", Duration.ofMinutes(1))).isFalse();
            case "localPersist" -> assertThat(cache.persist("k")).isFalse();
            default -> fail("未知操作");
        }
        assertThat(cache.get("k", String.class)).isEqualTo(remote.get("k", String.class));
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    void readOnlyCleanupFailurePreservesRemoteOutcome() {
        var broken = mock(CacheManager.class);
        when(broken.delete("k")).thenThrow(new IllegalStateException("evict"));
        doThrow(new IllegalStateException("clear")).when(broken).clear();
        var manager = new MultiLevelCacheManager(broken, remote, config);
        manager.set("k", "v");
        assertThat(remote.get("k", String.class)).contains("v");
        assertThat(manager.delete("k")).isTrue();
        manager.setAsync("k", "v").join();
        manager.clear();
        assertThat(remote.exists("k")).isFalse();
        verify(broken, times(3)).delete("k");
        verify(broken).clear();
    }

    @Test
    void fullyDisabledLocalCacheIsNotTouched() {
        config.setL1ReadEnabled(false);
        local.set("k", "old");
        cache.set("k", "v");
        cache.delete("k");
        cache.clear();
        assertThat(local.get("k", String.class)).contains("old");
    }

    @Test
    @SuppressWarnings("unchecked")
    void confirmedOverridesStayInControlOfReadsAndWrites() {
        RedisTemplate<String, Object> template = mock(RedisTemplate.class);
        var calls = new AtomicInteger();
        class Wrapped extends DefaultCacheManager {
            Wrapped() { super(template); }
            @Override public void set(String key, Object value, Duration ttl) { fail("legacy"); }
            @Override public <T> java.util.Optional<T> get(String key, Class<T> type) {
                throw new AssertionError("legacy");
            }
        }
        var backend = new Wrapped() {
            @Override public void setConfirmed(String key, Object value, Duration ttl) { calls.incrementAndGet(); }
            @Override public <T> Snapshot<T> getWithTtl(String key, Class<T> type) {
                return new Snapshot<>(java.util.Optional.of(type.cast("safe")), 10000);
            }
        };
        var manager = new MultiLevelCacheManager(local, backend);
        manager.set("k", "v");
        assertThat(calls).hasValue(1);
        assertThat(manager.get("other", String.class)).contains("safe");
        verifyNoInteractions(template);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedClearInvalidatesCopiesWithoutHidingScanFailure() {
        RedisTemplate<String, Object> template = mock(RedisTemplate.class);
        var failure = new IllegalStateException("scan interrupted");
        when(template.scan(any(org.springframework.data.redis.core.ScanOptions.class))).thenThrow(failure);
        var manager = new MultiLevelCacheManager(local, new DefaultCacheManager(template));
        var events = mock(io.nebula.data.cache.sync.CacheInvalidationBroadcaster.class);
        manager.setInvalidationBroadcaster(events);
        local.set("k", "stale");
        assertThatThrownBy(manager::clear).hasCause(failure);
        assertThat(local.exists("k")).isFalse();
        verify(events).publishClear();
        assertThatThrownBy(manager::clearL2).isSameAs(failure);
        verify(template, never()).delete(anyCollection());
    }

    @Test
    void inheritedAsyncWritesPropagateTimedOverrideFailureAndEvictUnconfirmedValues() {
        var calls = new AtomicInteger();
        var extension = new DefaultCacheManager(new RedisTemplate<>()) {
            @Override public void set(String key, Object value, Duration ttl) {
                calls.incrementAndGet();
                if ("fail".equals(value)) throw new IllegalArgumentException("fail");
            }
        };
        var manager = new MultiLevelCacheManager(local, extension);
        local.set("k", "old");
        manager.setAsync("k", "rejected").join();
        assertThat(local.exists("k")).isFalse();
        local.set("k", "old");
        assertThatThrownBy(() -> manager.setAsync("k", "fail").join())
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThat(local.exists("k")).isFalse();
        assertThat(calls).hasValue(2);
    }

    @Test
    void inheritedAsyncMutationsPreferMoreSpecificConfirmations() {
        class Legacy extends DefaultCacheManager {
            Legacy() { super(new RedisTemplate<>()); }
            @Override public void set(String key, Object value) { fail("legacy"); }
            @Override public void set(String key, Object value, Duration ttl) { fail("legacy"); }
            @Override public boolean delete(String key) { throw new AssertionError("legacy"); }
        }
        var calls = new AtomicInteger();
        var extension = new Legacy() {
            @Override public void setConfirmed(String key, Object value, Duration ttl) { calls.incrementAndGet(); }
            @Override public boolean deleteConfirmed(String key) { calls.incrementAndGet(); return false; }
        };
        extension.setAsync("k", "v").join();
        var manager = new MultiLevelCacheManager(local, extension);
        manager.setAsync("k", "v").join();
        assertThat(local.get("k", String.class)).contains("v");
        assertThat(manager.deleteAsync("k").join()).isFalse();
        assertThat(calls).hasValue(3);
    }

    @Test
    void proxyExposesOnlyMarkerNotBusinessValueThroughObjectRead() {
        var proxy = (CacheManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CacheManager.class}, (instance, method, args) -> {
                    if (method.getName().equals("getName")) return "proxy";
                    assertThat(method.getName()).isEqualTo("get");
                    if (args[1] == String.class) return java.util.Optional.empty();
                    return java.util.Optional.of("empty".equals(args[0]) ? MultiLevelCacheManager.NULL_SENTINEL : "hidden");
                });
        config.setNullCachingEnabled(true);
        config.setL2WriteEnabled(false);
        var manager = new MultiLevelCacheManager(local, proxy, config);
        local.set("k", "old");
        assertThat(manager.get("k", String.class)).isEmpty();
        assertThat(manager.getOrSet("k", String.class, () -> "filtered")).isEqualTo("filtered");
        assertThat(manager.getOrSet("empty", String.class, () -> "unexpected")).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void customLocalBackendAlwaysFiltersByRequestedType(boolean cacheNulls) {
        var calls = new AtomicInteger();
        var backend = new LocalCacheManager() {
            @Override public <T> java.util.Optional<T> get(String key, Class<T> type) {
                calls.incrementAndGet();
                return type == String.class ? java.util.Optional.empty() : super.get(key, type);
            }
        };
        try {
            var manager = new MultiLevelCacheManager(local, backend);
            manager.getConfig().setNullCachingEnabled(cacheNulls);
            local.set("k", "local");
            backend.set("k", "secret");
            assertThat(manager.get("k", String.class)).isEmpty();
            assertThat(manager.getAsync("k", String.class).join()).isEmpty();
            assertThat(manager.getOrSet("k", String.class, () -> "loaded")).isEqualTo("loaded");
            assertThat(calls).hasValue(cacheNulls ? 8 : 4);
            assertThat(backend.get("k", Object.class)).contains("secret");
            if (cacheNulls) {
                backend.set("null", MultiLevelCacheManager.NULL_SENTINEL);
                assertThat(manager.getOrSet("null", String.class, () -> "unexpected")).isNull();
            }
            manager.getConfig().setL2ReadEnabled(false);
            local.set("k", "local");
            assertThat(manager.get("k", String.class)).contains("local");
        } finally {
            backend.destroy();
        }
    }

    @Test
    void explicitAsyncDeleteOnSpringTargetRemainsInControl() {
        var invoked = new AtomicInteger();
        var backend = new DefaultCacheManager(new RedisTemplate<>()) {
            @Override public boolean delete(String key) { throw new AssertionError("sync"); }
            @Override public CompletableFuture<Boolean> deleteAsync(String key) {
                invoked.incrementAndGet();
                return CompletableFuture.completedFuture(false);
            }
        };
        var factory = new org.springframework.aop.framework.ProxyFactory(backend);
        factory.setProxyTargetClass(true);
        var manager = new MultiLevelCacheManager(local, (CacheManager) factory.getProxy());
        assertThat(manager.deleteAsync("k").join()).isFalse();
        assertThat(invoked).hasValue(1);
    }
}
