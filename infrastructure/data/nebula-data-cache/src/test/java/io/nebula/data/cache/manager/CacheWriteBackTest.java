package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager;
import io.nebula.data.cache.sync.CacheInvalidationBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CacheWriteBackTest {
    private final LocalCacheManager local = new LocalCacheManager();
    private final DefaultCacheManager remote = mock(DefaultCacheManager.class);
    private final MultiLevelCacheManager cache = new MultiLevelCacheManager(local, remote);

    @AfterEach
    void close() {
        local.destroy();
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingSyncConfirmationMustNotPublishLocally() {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var unconfirmed = new MultiLevelCacheManager(local, new DefaultCacheManager(redis));
        local.set("k", "old");
        assertThatThrownBy(() -> unconfirmed.set("k", "new"))
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    void disabledRemoteWritesUseOnlyLocalCache() {
        cache.getConfig().setL2WriteEnabled(false);
        cache.setAsync("k", "value").join();
        assertThat(local.get("k", String.class)).contains("value");
        assertThat(cache.expire("k", Duration.ofSeconds(30))).isTrue();
        verify(remote, never()).expire(anyString(), any());
        assertThat(cache.persist("k")).isTrue();
        assertThat(local.getExpire("k")).isEqualTo(Duration.ofSeconds(-1));
        assertThat(cache.deleteAsync("k").join()).isTrue();
        verify(remote, never()).persist(anyString());
        verify(remote, never()).setAsync(anyString(), any());
        verify(remote, never()).deleteAsync(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"increment", "delete", "deleteAsync", "persist", "expire", "set", "evict", "clear", "remoteClear"})
    void invalidationWhileReadingPreventsOldValueFromReturningToLocalCache(String operation) throws Exception {
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        when(remote.getWithTtl("k", String.class)).thenAnswer(inv -> {
            read.countDown();
            assertThat(resume.await(3, TimeUnit.SECONDS)).isTrue();
            return new DefaultCacheManager.Snapshot<>(Optional.of("old"), 10000);
        });
        var pending = cache.getAsync("k", String.class);
        try {
            assertThat(read.await(3, TimeUnit.SECONDS)).isTrue();
            switch (operation) {
                case "increment" -> cache.increment("k");
                case "persist" -> cache.persist("k");
                case "expire" -> cache.expire("k", Duration.ofSeconds(8));
                case "delete" -> cache.delete("k");
                case "deleteAsync" -> {
                    when(remote.deleteAsync("k")).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(true));
                    cache.deleteAsync("k").join();
                }
                case "set" -> cache.set("k", "new");
                case "evict" -> cache.onRemoteEvict("k");
                case "clear" -> cache.clear();
                case "remoteClear" -> cache.onRemoteClear();
            }
        } finally {
            resume.countDown();
        }
        assertThat(pending.get(3, TimeUnit.SECONDS)).contains("old");
        assertThat(local.get("k", String.class)).isEqualTo("set".equals(operation) ? Optional.of("new") : Optional.empty());
    }

    @ParameterizedTest
    @ValueSource(longs = {-2, 0, 1})
    void unknownAndExhaustedTtlNeverPopulateLocalCache(long ttl) {
        when(remote.getWithTtl("k", String.class)).thenAnswer(inv -> {
            if (ttl > 0) {
                Thread.sleep(10);
            }
            return new DefaultCacheManager.Snapshot<>(Optional.of("value"), ttl);
        });
        assertThat(cache.get("k", String.class)).contains("value");
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void deniedScriptFallsBackToGetWithoutPopulatingLocalCache() {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        doThrow(new IllegalStateException("NOPERM")).when(redis).execute(any(RedisScript.class), anyList());
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("nebula:cache:k")).thenReturn("v");
        var manager = new MultiLevelCacheManager(local, new DefaultCacheManager(redis));
        assertThat(manager.get("k", String.class)).contains("v");
        assertThat(local.exists("k")).isFalse();
        verify(values).get("nebula:cache:k");
    }

    @Test
    void disabledLocalReadsSkipAtomicSnapshot() {
        cache.getConfig().setL1ReadEnabled(false);
        when(remote.get("k", String.class)).thenReturn(Optional.of("v"));
        assertThat(cache.getAsync("k", String.class).join()).contains("v");
        verify(remote, never()).getWithTtl(anyString(), any());
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    void expiryElapsedDuringRemoteUpdateDoesNotExtendLocalLifetime() {
        Duration ttl = Duration.ofMillis(10);
        var first = mock(CacheManager.class);
        var manager = new MultiLevelCacheManager(first, remote);
        when(remote.expire("k", ttl)).thenAnswer(inv -> {
            Thread.sleep(40);
            return true;
        });
        assertThat(manager.expire("k", ttl)).isTrue();
        verify(first, never()).expire(anyString(), any());
        verify(first).delete("k");
    }

    @Test
    void customRemoteHasNoAtomicExpirationGuarantee() {
        var custom = mock(CacheManager.class);
        when(custom.get("k", String.class)).thenReturn(Optional.of("v"));
        assertThat(new MultiLevelCacheManager(local, custom).get("k", String.class)).contains("v");
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    void uncertainCounterResultStillEvictsAndPublishesOnce() {
        var broadcaster = mock(CacheInvalidationBroadcaster.class);
        cache.setInvalidationBroadcaster(broadcaster);
        local.set("k", 1);
        when(remote.increment("k")).thenThrow(new IllegalStateException("timeout"));
        assertThatThrownBy(() -> cache.increment("k")).isInstanceOf(IllegalStateException.class);
        verify(remote).increment("k");
        verify(broadcaster).publishEvict("k");
        assertThat(local.exists("k")).isFalse();
    }
}
