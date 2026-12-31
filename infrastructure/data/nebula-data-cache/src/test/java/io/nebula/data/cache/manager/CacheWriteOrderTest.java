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
        if (action.equals("wait")) assertThat(caller.get()).isTrue();
        if (action.equals("cancel")) assertThat(caller).isCancelled();
        var write = manager.setAsync("k", "new");
        write.cancel(false);
        release.complete(null);
        assertThat(local.get("k", String.class)).contains("new");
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
        assertThat(local.get("k", String.class)).contains("ok");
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
}
