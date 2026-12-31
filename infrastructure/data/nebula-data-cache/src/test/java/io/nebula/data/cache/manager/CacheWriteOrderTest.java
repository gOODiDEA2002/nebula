package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.LocalCacheManager;
import io.nebula.data.cache.sync.CacheInvalidationBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
class CacheWriteOrderTest {
    private final LocalCacheManager local = new LocalCacheManager();
    private final LocalCacheManager remote = new LocalCacheManager() {
        @Override public long increment(String key) {
            set(key, 1L);
            return 1L;
        }
    };
    private final MultiLevelCacheManager cache = new MultiLevelCacheManager(local, remote);
    private final CompletableFuture<Void> entered = new CompletableFuture<>();
    private final CompletableFuture<Void> release = new CompletableFuture<>();

    @AfterEach
    void close() {
        release.complete(null);
        local.destroy();
        remote.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "deleteAsync", "set", "setAsync", "expire", "persist", "counter",
            "clear", "clearL1", "clearL2", "remoteClear", "remoteEvict"})
    void invalidationDiscardsTheRunningLoad(String action) throws Exception {
        var old = CompletableFuture.supplyAsync(() -> cache.getOrSet("k", String.class, () -> {
            entered.complete(null);
            release.join();
            return "old";
        }));
        entered.get(3, TimeUnit.SECONDS);
        switch (action) {
            case "delete" -> cache.delete(List.of("k"));
            case "deleteAsync" -> cache.deleteAsync("k").join();
            case "set" -> cache.set("k", "new");
            case "setAsync" -> cache.setAsync("k", "new").join();
            case "expire" -> cache.expire("k", Duration.ofSeconds(10));
            case "persist" -> cache.persist("k");
            case "counter" -> cache.increment("k");
            case "clear" -> cache.clear();
            case "clearL1" -> cache.clearL1();
            case "clearL2" -> cache.clearL2();
            case "remoteClear" -> cache.onRemoteClear();
            case "remoteEvict" -> cache.onRemoteEvict("k");
            default -> fail("未知操作");
        }
        var expected = remote.get("k", Object.class);
        var expectedLocal = local.get("k", Object.class);
        release.complete(null);
        assertThat(old.get()).isEqualTo("old");
        assertThat(remote.get("k", Object.class)).isEqualTo(expected);
        assertThat(local.get("k", Object.class)).isEqualTo(expectedLocal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"clear", "delete", "set", "evict"})
    void submittedWriteBackCannotOvertakeMutation(String action) throws Exception {
        var delayed = new LocalCacheManager() {
            @Override public void set(String key, Object value, Duration ttl) {
                if ("old".equals(value)) {
                    entered.complete(null);
                    release.join();
                }
                super.set(key, value, ttl);
            }
        };
        try {
            var manager = new MultiLevelCacheManager(local, delayed);
            var old = CompletableFuture.supplyAsync(() -> manager.getOrSet("Aa", String.class, () -> "old"));
            entered.get(3, TimeUnit.SECONDS);
            manager.set("BB", "parallel"); // 与 Aa 的 hashCode 相同
            CompletableFuture<?> pending = switch (action) {
                case "set" -> manager.setAsync("Aa", "new");
                case "delete" -> manager.deleteAsync("Aa");
                case "clear" -> CompletableFuture.runAsync(manager::clear);
                default -> {
                    manager.onRemoteEvict("Aa");
                    yield CompletableFuture.completedFuture(null);
                }
            };
            if (!action.equals("evict")) assertThat(pending).isNotDone();
            release.complete(null);
            assertThat(old.get()).isEqualTo("old");
            pending.get();
            if (action.equals("set")) {
                assertThat(delayed.get("Aa", String.class)).contains("new");
                assertThat(manager.get("Aa", String.class)).contains("new");
            } else {
                assertThat(local.exists("Aa")).isFalse();
                if (!action.equals("evict")) assertThat(delayed.exists("Aa")).isFalse();
            }
        } finally {
            release.complete(null);
            delayed.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "complete", "timeout", "wait"})
    void callerCannotSuppressInvalidation(String action) throws Exception {
        var backend = mock(CacheManager.class);
        var manager = new MultiLevelCacheManager(local, backend);
        var notices = mock(CacheInvalidationBroadcaster.class);
        manager.setInvalidationBroadcaster(notices);
        var deleted = new CompletableFuture<Boolean>();
        when(backend.deleteAsync("k")).thenReturn(deleted);
        when(backend.setAsync("k", "new")).thenReturn(release);
        local.set("k", "old");
        var caller = manager.deleteAsync("k");
        switch (action) {
            case "cancel" -> caller.cancel(false);
            case "complete" -> caller.complete(false);
            case "timeout" -> assertThatThrownBy(() -> caller.orTimeout(1, TimeUnit.MILLISECONDS).join())
                    .hasCauseInstanceOf(TimeoutException.class);
            default -> assertThat(caller).isNotDone();
        }
        deleted.complete(false);
        assertThat(local.exists("k")).isFalse();
        if (action.equals("wait")) assertThat(caller.get()).isFalse();
        if (action.equals("cancel")) assertThat(caller).isCancelled();
        local.set("k", "stale");
        var write = manager.setAsync("k", "new");
        write.cancel(false);
        release.complete(null);
        // 两参数扩展没有传回实际期限，调用者取消后仍须驱逐旧值。
        assertThat(local.exists("k")).isFalse();
        verify(notices, times(2)).publishEvict("k");
        verify(backend).deleteAsync("k");
        verify(backend).setAsync("k", "new");
    }

    @Test
    void failedRemoteActionInvalidatesAndReleasesTheNextWrite() {
        var backend = mock(CacheManager.class);
        var manager = new MultiLevelCacheManager(local, backend);
        var notices = mock(CacheInvalidationBroadcaster.class);
        manager.setInvalidationBroadcaster(notices);
        when(backend.setAsync("k", "new")).thenReturn(release);
        local.set("k", "old");
        var caller = manager.setAsync("k", "new");
        var error = new IllegalArgumentException("unknown");
        release.completeExceptionally(error);
        assertThatThrownBy(caller::join).hasCause(error);
        assertThat(local.exists("k")).isFalse();
        verify(notices).publishEvict("k");
        manager.set("k", "ok");
        verify(backend).set("k", "ok", manager.getConfig().getDefaultTtl());
        // 未知后端不能确认写入内容，后续操作已发出，但不能发布未经核验的本地值。
        assertThat(local.exists("k")).isFalse();
    }

    @Test
    void localDeleteCannotMaskAnUnconfirmedRemoteDelete() {
        var backend = mock(CacheManager.class);
        var manager = new MultiLevelCacheManager(local, backend);
        var notices = mock(CacheInvalidationBroadcaster.class);
        manager.setInvalidationBroadcaster(notices);
        local.set("k", "old");
        when(backend.deleteAsync("k")).thenReturn(CompletableFuture.completedFuture(null));
        assertThatThrownBy(() -> manager.deleteAsync("k").join()).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(local.exists("k")).isFalse();
        verify(notices).publishEvict("k");
    }

    @Test
    void independentExplicitWritesCanOverlapButDeleteWaitsForBoth() throws Exception {
        var slow = new LocalCacheManager() {
            @Override public void set(String key, Object value, Duration ttl) {
                if ("first".equals(value)) {
                    entered.complete(null);
                    release.join();
                }
                super.set(key, value, ttl);
            }
        };
        try {
            var manager = new MultiLevelCacheManager(local, slow);
            var first = CompletableFuture.runAsync(() -> manager.set("k", "first"));
            try {
                entered.get(3, TimeUnit.SECONDS);
                CompletableFuture.runAsync(() -> manager.set("k", "second")).get(3, TimeUnit.SECONDS);
                var delete = manager.deleteAsync("k");
                assertThat(delete).isNotDone();
                release.complete(null);
                assertThat(delete.get(3, TimeUnit.SECONDS)).isTrue();
                assertThat(slow.exists("k")).isFalse();
                assertThat(local.exists("k")).isFalse();
            } finally {
                release.complete(null);
                first.get(3, TimeUnit.SECONDS);
            }
        } finally {
            slow.destroy();
        }
    }

    @Test
    void failedBroadcastDoesNotChangeResultsOrHideFailure() {
        var notices = mock(CacheInvalidationBroadcaster.class);
        doThrow(new IllegalStateException("通知失败")).when(notices).publishEvict(anyString());
        doThrow(new IllegalStateException("通知失败")).when(notices).publishClear();
        cache.setInvalidationBroadcaster(notices);
        assertThat(cache.getOrSet("k", String.class, () -> "v")).isEqualTo("v");
        assertThat(remote.get("k", String.class)).contains("v");
        assertThat(local.get("k", String.class)).contains("v");
        assertThat(cache.delete("k")).isTrue();
        cache.setAsync("k", "new").join();
        assertThat(cache.deleteAsync("k").join()).isTrue();
        assertThat(cache.increment("k")).isOne();
        assertThat(cache.expire("k", Duration.ofSeconds(3))).isTrue();
        assertThat(cache.persist("k")).isTrue();
        cache.clear();
        verify(notices, times(7)).publishEvict("k");
        verify(notices).publishClear();
        var backend = mock(CacheManager.class);
        var failure = new IllegalArgumentException("原始异常");
        when(backend.deleteAsync("broken")).thenReturn(CompletableFuture.failedFuture(failure));
        var manager = new MultiLevelCacheManager(local, backend);
        manager.setInvalidationBroadcaster(notices);
        assertThatThrownBy(() -> manager.deleteAsync("broken").join()).hasCause(failure);
        assertThat(failure.getSuppressed()).isEmpty();
        verify(notices).publishEvict("broken");
    }

    @Test
    void asyncTtlIsCapturedBeforeQueueingButAgesOnlyAfterSubmission() throws Exception {
        class Delayed extends LocalCacheManager implements AsyncTtlCache {
            @Override public CompletableFuture<Void> setAsync(String key, Object value, Duration ttl) {
                if ("queued".equals(value)) {
                    assertThat(local.exists(key)).isFalse();
                }
                super.set(key, value, ttl);
                return value.equals("slow") ? release : CompletableFuture.completedFuture(null);
            }
        }
        var backend = new Delayed();
        try {
            var config = MultiLevelCacheConfig.defaultConfig();
            var manager = new MultiLevelCacheManager(local, backend, config);
            config.setDefaultTtl(Duration.ofMillis(50));
            local.set("k", "old");
            var slow = manager.setAsync("k", "slow");
            config.setDefaultTtl(Duration.ofSeconds(2));
            var queued = manager.setAsync("k", "queued");
            config.setDefaultTtl(Duration.ofHours(2));
            Thread.sleep(90);
            release.complete(null);
            slow.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
            assertThat(local.getExpire("k")).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(2));
            assertThat(backend.getExpire("k")).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(2));
            config.setL2WriteEnabled(false);
            manager.setAsync("local", "v").join();
            assertThat(local.getExpire("local")).isPositive().isLessThanOrEqualTo(Duration.ofHours(1));
            assertThat(manager.deleteAsync("local").join()).isTrue();
            assertThat(manager.delete("local")).isFalse();
        } finally {
            backend.destroy();
        }
    }

    @Test
    void cleanupAndBroadcastFailuresCannotReplaceRemoteFailure() {
        var notices = mock(CacheInvalidationBroadcaster.class);
        var l1 = mock(CacheManager.class);
        var l2 = mock(CacheManager.class);
        var manager = new MultiLevelCacheManager(l1, l2);
        manager.setInvalidationBroadcaster(notices);
        var remoteFailure = new IllegalStateException("远端清空失败");
        var localFailure = new IllegalStateException("本地清空失败");
        doThrow(remoteFailure).when(l2).clear();
        doThrow(localFailure).when(l1).clear();
        doThrow(new IllegalStateException("广播失败")).when(notices).publishClear();
        assertThatThrownBy(manager::clear).hasCause(remoteFailure);
        assertThat(remoteFailure.getSuppressed()).containsExactly(localFailure);
        verify(notices).publishClear();
        when(l2.deleteAsync("key")).thenReturn(CompletableFuture.completedFuture(true));
        when(l1.delete("key")).thenThrow(localFailure);
        assertThat(manager.deleteAsync("key").join()).isTrue();
        verify(notices).publishEvict("key");
    }
}
