package io.nebula.data.cache.manager.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证缓存 key 命名空间化与 clear() 的安全性：
 * - 所有 key 统一加前缀存储；
 * - clear() 用 SCAN 按前缀圈定，绝不 KEYS "*" 清全库；
 * - 无前缀时 clear() 拒绝执行。
 */
@ExtendWith(MockitoExtension.class)
class DefaultCacheManagerKeyPrefixTest {

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private ValueOperations<String, Object> valueOps;

    private DefaultCacheManager manager;

    @BeforeEach
    void setUp() {
        manager = new DefaultCacheManager(redisTemplate);
        manager.setKeyPrefix("nebula:cache:");
    }

    @Test
    void setAppliesKeyPrefix() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        manager.set("orders:1", "v");

        verify(valueOps).set(eq("nebula:cache:orders:1"), eq("v"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncCommandsDoNotTreatAnUnconfirmedResultAsSuccess() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.set(eq("nebula:cache:orders:1"), eq("v"), any(Consumer.class))).thenReturn(null, false);
        when(redisTemplate.delete("nebula:cache:orders:1")).thenReturn(null);
        assertThatThrownBy(() -> manager.setAsync("orders:1", "v").join())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.setAsync("orders:1", "v").join())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.deleteAsync("orders:1").join())
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void healthProbeRequiresConfirmedConditionalWriteAndNeverDeletesOnCollision() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), eq("ok"), eq(Duration.ofSeconds(1))))
                .thenReturn(false, null).thenThrow(new IllegalStateException("拒写"));
        for (int i = 0; i < 3; i++) {
            assertThat(manager.isAvailable()).isFalse();
        }
        verify(redisTemplate, times(3)).opsForValue();
        verify(valueOps, times(3)).setIfAbsent(anyString(), eq("ok"), eq(Duration.ofSeconds(1)));
        verifyNoMoreInteractions(redisTemplate, valueOps);
    }

    @Test
    void failedStandaloneFillDoesNotRepeatTheLoadOrFallbackToSet() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        String key = "nebula:cache:missing";
        when(valueOps.setIfAbsent(key, "ok")).thenReturn(null, false).thenThrow(new IllegalStateException("断连"));
        var loads = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            assertThat(manager.getOrSet("missing", String.class, () -> {
                loads.incrementAndGet();
                return "ok";
            })).isEqualTo("ok");
        }
        assertThat(loads).hasValue(3);
        verify(valueOps, times(3)).get(key);
        verify(valueOps, times(3)).setIfAbsent(key, "ok");
        verifyNoMoreInteractions(valueOps);
    }

    @Test
    void clearRefusesWhenPrefixBlank() {
        manager.setKeyPrefix("");

        manager.clear();

        verify(redisTemplate, never()).scan(any(ScanOptions.class));
        verify(redisTemplate, never()).delete(anyCollection());
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearUsesScanNotBlockingKeysStar() {
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenReturn(false);
        when(redisTemplate.scan(any(ScanOptions.class))).thenReturn(cursor);

        manager.clear();

        verify(redisTemplate).scan(any(ScanOptions.class));
        verify(redisTemplate, never()).keys(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedOrOutOfScopeScanNeverDeletesAPartialResult() {
        Cursor<String> cursor = mock(Cursor.class);
        when(redisTemplate.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true).thenThrow(new IllegalStateException("lost"));
        when(cursor.next()).thenReturn("nebula:cache:x");
        assertThatThrownBy(manager::clear).hasMessage("lost");
        org.mockito.Mockito.doReturn(true, false).when(cursor).hasNext();
        when(cursor.next()).thenReturn("another:cache:x");
        assertThatThrownBy(manager::clear).isInstanceOf(IllegalStateException.class);
        verify(redisTemplate, never()).delete(anyCollection());
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearCountsOnlyConfirmedDeletesAndNeverRetries() {
        Cursor<String> cursor = mock(Cursor.class);
        when(redisTemplate.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, true, false, true, false, true, false);
        when(cursor.next()).thenReturn("nebula:cache:a", "nebula:cache:b");
        when(redisTemplate.delete(anyCollection())).thenReturn(1L).thenReturn(null)
                .thenThrow(new IllegalStateException("lost ack"));
        manager.clear();
        assertThatThrownBy(manager::clear).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(manager::clear).hasMessage("lost ack");
        org.assertj.core.api.Assertions.assertThat(manager.getStats().getEvictionCount()).isOne();
        verify(redisTemplate, org.mockito.Mockito.times(3)).delete(anyCollection());
    }
}
