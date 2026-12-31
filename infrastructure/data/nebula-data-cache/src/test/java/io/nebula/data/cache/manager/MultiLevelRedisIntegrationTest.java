package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager;
import io.nebula.data.cache.sync.CacheInvalidationBroadcaster;
import io.nebula.data.cache.sync.RedisCacheInvalidationBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class MultiLevelRedisIntegrationTest {
    private final String prefix = "cache-test:" + UUID.randomUUID() + ":";
    private final LocalCacheManager first = new LocalCacheManager();
    private final LocalCacheManager second = new LocalCacheManager();
    private final MultiLevelCacheConfig config = MultiLevelCacheConfig.defaultConfig();
    private LettuceConnectionFactory factory;
    private DefaultCacheManager remote;
    private MultiLevelCacheManager cache;

    @BeforeEach
    void init() {
        factory = connection();
        remote = backend(factory, new RedisTemplate<>());
        cache = new MultiLevelCacheManager(first, remote, config);
    }

    private LettuceConnectionFactory connection() {
        var client = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("NEBULA_TEST_REDIS_PORT")));
        client.afterPropertiesSet();
        return client;
    }

    private DefaultCacheManager backend(LettuceConnectionFactory client, RedisTemplate<String, Object> template) {
        template.setConnectionFactory(client);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new GenericJacksonJsonRedisSerializer(JsonMapper.builder().build()));
        template.afterPropertiesSet();
        var manager = new DefaultCacheManager(template);
        manager.setKeyPrefix(prefix);
        return manager;
    }

    @AfterEach
    void close() {
        first.destroy();
        second.destroy();
        remote.clear();
        factory.destroy();
    }

    @Test
    void expireNeverExtendsAReplacedCopy() {
        var peer = new MultiLevelCacheManager(second, remote, config);
        var events = mock(CacheInvalidationBroadcaster.class);
        cache.setInvalidationBroadcaster(events);
        doAnswer(call -> {
            peer.onRemoteEvict(call.getArgument(0));
            return null;
        }).when(events).publishEvict(anyString());
        for (String key : new String[]{"missing", "shorter", "longer"}) {
            remote.set(key, "old", Duration.ofSeconds(10));
            assertThat(cache.get(key, String.class)).contains("old");
            assertThat(peer.get(key, String.class)).contains("old");
            if (key.equals("missing")) remote.delete(key);
            else remote.set(key, "new");
            var ttl = Duration.ofSeconds(key.equals("shorter") ? 3 : 30);
            assertThat(cache.expire(key, ttl)).isEqualTo(!key.equals("missing"));
            assertThat(first.exists(key)).isFalse();
            assertThat(second.exists(key)).isFalse();
            verify(events).publishEvict(key);
            if (!key.equals("missing")) {
                assertThat(cache.get(key, String.class)).contains("new");
                assertThat(first.getExpire(key)).isPositive().isLessThanOrEqualTo(ttl);
            }
        }
    }

    @Test
    void syncWriteRequiresConfirmationButSuccessfulLoadsStillReturn() {
        var client = connection();
        var writer = new MultiLevelCacheManager(first, backend(client, new RedisTemplate<>()), config);
        var events = mock(CacheInvalidationBroadcaster.class);
        writer.setInvalidationBroadcaster(events);
        client.destroy();
        remote.set("k", "old");
        first.set("k", "old");
        assertThatThrownBy(() -> writer.set("k", "new")).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(first.exists("k")).isFalse();
        assertThat(remote.get("k", String.class)).contains("old");
        verify(events).publishEvict("k");
        first.set("bad-expiry", "stale");
        assertThat(writer.expire("bad-expiry", Duration.ofSeconds(3))).isFalse();
        assertThat(first.exists("bad-expiry")).isFalse();
        config.setNullCachingEnabled(true);
        assertThat(writer.getOrSet("load", String.class, () -> "value")).isEqualTo("value");
        assertThat(writer.getOrSet("empty", String.class, () -> null)).isNull();
        for (String key : new String[]{"load", "empty"}) {
            assertThat(first.exists(key)).isFalse();
            verify(events).publishEvict(key);
        }
    }

    @Test
    void lostSyncReplyDoesNotRepeatSetOrPublishLocalValue() {
        var lost = new IllegalStateException("确认丢失");
        var template = new RedisTemplate<String, Object>() {
            int commands;
            @Override public <T> T execute(RedisCallback<T> action, boolean expose, boolean pipeline) {
                var result = super.execute(action, expose, pipeline);
                if (++commands == 1) throw lost;
                return result;
            }
        };
        var writer = new MultiLevelCacheManager(first, backend(factory, template), config);
        var events = mock(CacheInvalidationBroadcaster.class);
        doThrow(new IllegalStateException("广播失败")).when(events).publishEvict("sync");
        writer.setInvalidationBroadcaster(events);
        first.set("sync", "old");
        var ttl = Duration.ofSeconds(20);
        assertThatThrownBy(() -> writer.set("sync", "new", ttl)).hasCause(lost);
        assertThat(template.commands).isOne();
        verify(events).publishEvict("sync");
        assertThat(first.exists("sync")).isFalse();
        assertThat(remote.get("sync", String.class)).contains("new");
        assertThat(remote.getExpire("sync")).isPositive().isLessThanOrEqualTo(ttl);
        reset(events);
        writer.set("sync", "next", ttl);
        assertThat(template.commands).isEqualTo(2);
        assertThat(first.get("sync", String.class)).contains("next");
        assertThat(remote.get("sync", String.class)).contains("next");
    }

    @Test
    void shortTtlBoundsAllReadPaths() throws Exception {
        for (String key : new String[]{"sync", "async", "load"}) {
            remote.set(key, "v", Duration.ofMillis(600));
        }
        assertThat(cache.get("sync", String.class)).contains("v");
        assertThat(cache.getAsync("async", String.class).get(3, TimeUnit.SECONDS)).contains("v");
        assertThat(cache.getOrSet("load", String.class, () -> "wrong")).isEqualTo("v");
        for (String key : new String[]{"sync", "async", "load"}) {
            assertThat(first.getExpire(key)).isPositive().isLessThanOrEqualTo(Duration.ofMillis(600));
        }
        await().atMost(Duration.ofSeconds(3)).until(() -> !remote.exists("load"));
        assertThat(cache.get("sync", String.class)).isEmpty();
        assertThat(cache.getAsync("async", String.class).join()).isEmpty();
        assertThat(cache.getOrSet("load", String.class, () -> "new")).isEqualTo("new");
    }

    record Item(String name) {}

    @Test
    void permanentAndMissingKeysAndJsonConversion() {
        config.setL1WriteBackTtl(Duration.ofSeconds(2));
        remote.set("item", Map.of("name", "one"));
        assertThat(cache.get("item", Item.class)).contains(new Item("one"));
        assertThat(first.getExpire("item")).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(2));
        assertThat(cache.get("missing", String.class)).isEmpty();
        assertThat(first.exists("missing")).isFalse();
    }

    @Test
    void disconnectedWriterFailsAndInvalidatesInsteadOfPromisingLocalSuccess() {
        var client = connection();
        var writer = new MultiLevelCacheManager(first, backend(client, new RedisTemplate<>()), config);
        var events = mock(CacheInvalidationBroadcaster.class);
        writer.setInvalidationBroadcaster(events);
        client.destroy();
        for (String key : new String[]{"set", "delete"}) {
            remote.set(key, "old");
            first.set(key, "old");
        }

        assertThatThrownBy(() -> writer.setAsync("set", "new").join()).hasCauseInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> writer.deleteAsync("delete").join()).hasCauseInstanceOf(IllegalStateException.class);
        remote.set("persist", "old", Duration.ofMillis(1500));
        first.set("persist", "old", Duration.ofMillis(1500));
        assertThat(writer.persist("persist")).isFalse();
        for (String key : new String[]{"set", "delete", "persist"}) {
            verify(events).publishEvict(key);
            assertThat(first.exists(key)).isFalse();
            assertThat(remote.get(key, String.class)).contains("old");
        }
        await().atMost(Duration.ofSeconds(4)).until(() -> !remote.exists("persist"));
        assertThat(cache.get("persist", String.class)).isEmpty();
    }

    @Test
    void lostReplyEvictsBothNodesAndDoesNotRetryTheWrite() throws Exception {
        var lost = new IllegalStateException("确认丢失");
        var template = new RedisTemplate<String, Object>() {
            int commands;
            @Override public <T> T execute(RedisCallback<T> action, boolean expose, boolean pipeline) {
                var result = super.execute(action, expose, pipeline);
                if (++commands <= 2) throw lost;
                return result;
            }
        };
        var client = connection();
        try {
            var writer = new MultiLevelCacheManager(first, backend(client, template), config);
            var peer = new MultiLevelCacheManager(second, remote, config);
            var events = mock(CacheInvalidationBroadcaster.class);
            doAnswer(call -> {
                peer.onRemoteEvict(call.getArgument(0));
                return null;
            }).when(events).publishEvict(anyString());
            writer.setInvalidationBroadcaster(events);
            for (String key : new String[]{"set", "delete"}) {
                remote.set(key, "old");
                assertThat(cache.get(key, String.class)).contains("old");
                assertThat(peer.get(key, String.class)).contains("old");
            }

            assertThatThrownBy(() -> writer.setAsync("set", "new").join()).hasCause(lost);
            assertThatThrownBy(() -> writer.deleteAsync("delete").join()).hasCause(lost);
            assertThat(template.commands).isEqualTo(2);
            for (String key : new String[]{"set", "delete"}) {
                verify(events).publishEvict(key);
                assertThat(first.exists(key)).isFalse();
                assertThat(second.exists(key)).isFalse();
            }
            assertThat(remote.get("set", String.class)).contains("new");
            assertThat(remote.exists("delete")).isFalse();
            writer.setAsync("set", "next").get(3, TimeUnit.SECONDS);
            assertThat(remote.get("set", String.class)).contains("next");
            assertThat(writer.deleteAsync("delete").join()).isFalse();
            first.set("delete", "local");
            assertThat(writer.deleteAsync("delete").join()).isFalse();
            assertThat(first.exists("delete")).isFalse();
        } finally {
            client.destroy();
        }
    }

    @Test
    void persistDependsOnlyOnRemoteChangeAndAlwaysDiscardsOldCopies() throws Exception {
        var peer = new MultiLevelCacheManager(second, remote, config);
        var redis = new StringRedisTemplate(factory);
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        cache.setInvalidationBroadcaster(new RedisCacheInvalidationBroadcaster(redis, prefix,
                cache::onRemoteEvict, cache::onRemoteClear));
        listeners.addMessageListener(new RedisCacheInvalidationBroadcaster(redis, prefix,
                peer::onRemoteEvict, peer::onRemoteClear), new ChannelTopic(prefix));
        listeners.afterPropertiesSet();
        try {
            listeners.start();
            for (String key : new String[]{"missing", "permanent", "expiring"}) {
                remote.set(key, "old", Duration.ofSeconds(30));
                assertThat(cache.get(key, String.class)).contains("old");
                assertThat(peer.get(key, String.class)).contains("old");
            }
            remote.delete("missing");
            remote.set("permanent", "new");
            remote.set("expiring", "new", Duration.ofSeconds(30));
            for (String key : new String[]{"missing", "permanent", "expiring"}) {
                assertThat(cache.persist(key)).isEqualTo("expiring".equals(key));
                assertThat(first.exists(key)).isFalse();
                await().atMost(Duration.ofSeconds(3)).until(() -> !second.exists(key));
            }
            assertThat(cache.get("missing", String.class)).isEmpty();
            assertThat(cache.get("permanent", String.class)).contains("new");
            assertThat(remote.getWithTtl("expiring", String.class).ttlMillis()).isEqualTo(-1);
            assertThat(peer.get("expiring", String.class)).contains("new");
        } finally {
            listeners.destroy();
        }
    }

    @Test
    void cancelledWaitStillInvalidatesBothNodes() throws Exception {
        var peer = new MultiLevelCacheManager(second, remote, config);
        var gate = new CompletableFuture<Void>();
        var backend = new LocalCacheManager() {
            @Override public CompletableFuture<Boolean> deleteAsync(String key) {
                return gate.thenCompose(ignored -> remote.deleteAsync(key));
            }
        };
        var writer = new MultiLevelCacheManager(first, backend, config);
        var redis = new StringRedisTemplate(factory);
        writer.setInvalidationBroadcaster(new RedisCacheInvalidationBroadcaster(redis, prefix,
                writer::onRemoteEvict, writer::onRemoteClear));
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.addMessageListener(new RedisCacheInvalidationBroadcaster(redis, prefix,
                peer::onRemoteEvict, peer::onRemoteClear), new ChannelTopic(prefix));
        listeners.afterPropertiesSet();
        try {
            listeners.start();
            remote.set("cancel", "old");
            assertThat(cache.get("cancel", String.class)).contains("old");
            assertThat(peer.get("cancel", String.class)).contains("old");
            var waiting = writer.deleteAsync("cancel");
            assertThat(waiting.cancel(false)).isTrue();
            gate.complete(null);
            await().atMost(Duration.ofSeconds(3)).until(() ->
                    !first.exists("cancel") && !second.exists("cancel") && !remote.exists("cancel"));
            assertThat(waiting).isCancelled();
        } finally {
            listeners.destroy();
            backend.destroy();
        }
    }

    @Test
    void countChangesInvalidateBothNodesEvenAtZeroAndAfterListenerRestarts() throws Exception {
        var peer = new MultiLevelCacheManager(second, remote, config);
        var redis = new StringRedisTemplate(factory);
        var sender = new RedisCacheInvalidationBroadcaster(redis, prefix, cache::onRemoteEvict, cache::onRemoteClear);
        var receiver = new RedisCacheInvalidationBroadcaster(redis, prefix, peer::onRemoteEvict, peer::onRemoteClear);
        cache.setInvalidationBroadcaster(sender);
        peer.setInvalidationBroadcaster(receiver);
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        listeners.addMessageListener(receiver, new ChannelTopic(prefix));
        listeners.afterPropertiesSet();
        try {
            listeners.start();
            remote.set("count", 1);
            assertThat(cache.get("count", Integer.class)).contains(1);
            assertThat(peer.get("count", Integer.class)).contains(1);
            assertThat(cache.decrement("count")).isZero();
            assertThat(cache.get("count", Integer.class)).contains(0);
            await().atMost(Duration.ofSeconds(3)).until(() -> !second.exists("count"));
            assertThat(peer.get("count", Integer.class)).contains(0);
            listeners.stop();
            assertThat(cache.increment("count", 2)).isEqualTo(2);
            assertThat(peer.get("count", Integer.class)).contains(0);
            assertThat(cache.get("count", Integer.class)).contains(2);
            listeners.start();
            assertThat(cache.decrement("count", 1)).isOne();
            await().atMost(Duration.ofSeconds(3)).until(() -> !second.exists("count"));
            assertThat(peer.get("count", Integer.class)).contains(1);
            assertThat(cache.increment("count")).isEqualTo(2);
            await().atMost(Duration.ofSeconds(3)).until(() -> !second.exists("count"));
            assertThat(peer.get("count", Integer.class)).contains(2);
        } finally {
            listeners.destroy();
        }
    }

    @Test
    void deleteCountsOnlyRemoteChangesAndEvictsEvenWhenDisconnected() {
        var events = mock(CacheInvalidationBroadcaster.class);
        cache.setInvalidationBroadcaster(events);
        first.set("local", "stale");
        remote.set("remote", "old");
        cache.set("both", "old");
        assertThat(cache.delete(List.of("local", "remote", "both", "remote"))).isEqualTo(2);
        assertThat(first.exists("local")).isFalse();
        assertThat(remote.exists("remote")).isFalse();
        verify(events).publishEvict("remote");

        var client = connection();
        var writer = new MultiLevelCacheManager(first, backend(client, new RedisTemplate<>()), config);
        writer.setInvalidationBroadcaster(events);
        cache.set("disconnected", "old");
        client.destroy();
        assertThat(writer.delete("disconnected")).isFalse();
        assertThat(first.exists("disconnected")).isFalse();
        assertThat(remote.get("disconnected", String.class)).contains("old");
        verify(events, times(2)).publishEvict("disconnected");
    }

    @Test
    void lostDeleteReplyDoesNotEraseReplacementAndBatchContinues() {
        var template = new RedisTemplate<String, Object>() {
            int commands;
            @Override public <T> T execute(RedisCallback<T> action, boolean expose, boolean pipeline) {
                var result = super.execute(action, expose, pipeline);
                if (++commands == 1) {
                    remote.set("lost", "replacement");
                    throw new IllegalStateException("确认丢失");
                }
                return result;
            }
        };
        cache.set("lost", "old");
        cache.set("other", "old");
        var writer = new MultiLevelCacheManager(first, backend(factory, template), config);
        var events = mock(CacheInvalidationBroadcaster.class);
        writer.setInvalidationBroadcaster(events);
        assertThat(writer.delete(List.of("lost", "other"))).isOne();
        assertThat(template.commands).isEqualTo(2);
        verify(events).publishEvict("lost");
        assertThat(first.exists("lost")).isFalse();
        assertThat(remote.get("lost", String.class)).contains("replacement");
        assertThat(remote.exists("other")).isFalse();
        writer.set("lost", "next");
        assertThat(remote.get("lost", String.class)).contains("next");
    }

    @Test
    void asyncWriteHasSameShortDefaultTtlAsSyncWrite() {
        var raw = new StringRedisTemplate(factory);
        config.setDefaultTtl(Duration.ofMillis(500));
        cache.set("sync", "value");
        cache.setAsync("async", "value").join();
        for (String key : new String[]{"sync", "async"}) {
            assertThat(raw.getExpire(prefix + key, TimeUnit.MILLISECONDS)).isBetween(1L, 500L);
            assertThat(first.getExpire(key)).isPositive().isLessThanOrEqualTo(config.getDefaultTtl());
        }
        remote.setAsync("single", "v").join();
        assertThat(raw.getExpire(prefix + "single", TimeUnit.MILLISECONDS)).isEqualTo(-1L);
        await().atMost(Duration.ofSeconds(3)).until(() -> !remote.exists("async"));
        assertThat(cache.getOrSet("async", String.class, () -> "fresh")).isEqualTo("fresh");
    }

    @Test
    void nullMarkerStaysInternalOnlyWhenNegativeCachingIsEnabled() {
        String marker = "__NEBULA_NULL__";
        cache.setAsync("legacy", marker).join();
        assertThat(cache.get("legacy", String.class)).contains(marker);
        first.clear();
        config.setNullCachingEnabled(true);
        assertThat(cache.get("legacy", String.class)).isEmpty();
        assertThat(cache.get("legacy", Object.class)).isEmpty();
        assertThat(cache.get("legacy", Integer.class, 42)).isEqualTo(42);
        assertThat(cache.getAsync("legacy", Object.class).join()).isEmpty();
        assertThat(cache.getOrSet("legacy", Integer.class, () -> 1)).isNull();
        assertThat(cache.exists("legacy")).isTrue();
        assertThatThrownBy(() -> cache.set("literal", marker)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cache.setAsync("literal", marker)).isInstanceOf(IllegalArgumentException.class);
        assertThat(cache.getOrSet("literal", String.class, () -> marker)).isEqualTo(marker);
        assertThat(first.exists("literal")).isFalse();
        assertThat(remote.exists("literal")).isFalse();
        config.setNullValueTtl(Duration.ofMillis(400));
        assertThat(cache.getOrSet("empty", String.class, () -> null)).isNull();
        assertThat(remote.get("empty", String.class)).contains(marker);
        assertThat(cache.getOrSet("empty", String.class, () -> "unexpected")).isNull();
        await().atMost(Duration.ofSeconds(3)).until(() -> !remote.exists("empty"));
        assertThat(cache.getOrSet("empty", String.class, () -> "ok")).isEqualTo("ok");
    }

    @ParameterizedTest
    @ValueSource(strings = {"hit", "negative", "miss", "disconnected", "invalid-json", "wrong-type", "bad-reply", "get-only"})
    void retryRequiresConfirmedMiss(String mode) throws Exception {
        var client = connection();
        config.setNullCachingEnabled(true);
        config.setL1WriteBackEnabled(!mode.equals("disconnected"));
        var template = new RedisTemplate<String, Object>() {
            @Override public <R> R execute(RedisScript<R> script, List<String> keys, Object... args) {
                if (mode.equals("get-only")) throw new UnsupportedOperationException("脚本不可用");
                if (mode.equals("bad-reply")) return null;
                return super.execute(script, keys, args);
            }
        };
        var reader = new MultiLevelCacheManager(first, backend(client, template), config);
        var calls = new AtomicInteger();
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var original = new IllegalArgumentException("首次查询失败");
        var leader = new FutureTask<>(() -> reader.getOrSet("k", String.class, () -> {
            calls.incrementAndGet();
            started.complete(null);
            release.join();
            throw original;
        }));
        var waiter = new FutureTask<>(() -> reader.getOrSet("k", String.class, () -> {
            calls.incrementAndGet();
            return "second";
        }));
        try {
            Thread.ofPlatform().daemon().start(leader);
            started.get(3, TimeUnit.SECONDS);
            Thread waiting = Thread.ofPlatform().daemon().start(waiter);
            await().atMost(Duration.ofSeconds(3)).until(() -> Arrays.stream(waiting.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("awaitHandoff")));
            switch (mode) {
                case "negative" -> remote.set("k", "__NEBULA_NULL__");
                case "invalid-json" -> new StringRedisTemplate(factory).opsForValue().set(prefix + "k", "{");
                case "wrong-type" -> remote.set("k", 1);
                case "disconnected" -> {
                    remote.set("k", "concurrent");
                    client.destroy();
                }
                case "hit", "get-only" -> remote.set("k", "concurrent");
            }
            release.complete(null);
            assertThatThrownBy(() -> leader.get(3, TimeUnit.SECONDS)).hasCause(original);
            switch (mode) {
                case "hit", "get-only" -> assertThat(waiter.get(3, TimeUnit.SECONDS)).isEqualTo("concurrent");
                case "negative" -> assertThat(waiter.get(3, TimeUnit.SECONDS)).isNull();
                case "miss" -> assertThat(waiter.get(3, TimeUnit.SECONDS)).isEqualTo("second");
                default -> assertThatThrownBy(() -> waiter.get(3, TimeUnit.SECONDS))
                        .cause().satisfies(error -> assertThat(error.getSuppressed()).contains(original));
            }
            assertThat(calls).hasValue(mode.equals("miss") ? 2 : 1);
            if (mode.equals("get-only")) assertThat(first.exists("k")).isFalse();
            if (mode.equals("disconnected")) {
                assertThat(remote.get("k", String.class)).contains("concurrent");
                client.afterPropertiesSet();
            }
            first.clear();
            remote.delete("k");
            assertThat(reader.getOrSet("k", String.class, () -> "new")).isEqualTo("new");
        } finally {
            release.complete(null);
            client.destroy();
        }
    }

    @Test
    void legacyRedisSubclassCanWrapWritesAndRejectDeletes() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var wrapped = new DefaultCacheManager(template) {
            @Override public CompletableFuture<Void> setAsync(String key, Object value) {
                return super.setAsync(key, "wrapped-" + value);
            }
            @Override public boolean delete(String key) { return false; }
        };
        wrapped.setKeyPrefix(prefix);
        var manager = new MultiLevelCacheManager(first, wrapped);
        manager.setAsync("legacy", "plain").join();
        assertThat(remote.get("legacy", String.class)).contains("wrapped-plain");
        assertThat(new StringRedisTemplate(factory).getExpire(prefix + "legacy")).isEqualTo(-1L);
        assertThat(manager.delete("legacy")).isFalse();
        assertThat(remote.exists("legacy")).isTrue();
        assertThat(first.exists("legacy")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope[1]:", "缓存*?", "end\\", "[]**", "normal:"})
    void scanTreatsOnlyTheCallerPatternAsGlob(String suffix) {
        var raw = new StringRedisTemplate(factory);
        String scope = prefix + suffix;
        String other = prefix + "scope1:x";
        raw.opsForValue().set(other, "keep");
        remote.setKeyPrefix(scope);
        try {
            remote.set("x", "a");
            remote.set("y", "b");
            assertThat(remote.keys("*")).containsExactlyInAnyOrder("x", "y");
            assertThat(remote.scan("x*", 1)).containsExactly("x");
            assertThat(remote.getStats().getSize()).isEqualTo(2);
            cache.clear();
            assertThat(raw.hasKey(scope + "x")).isFalse();
            assertThat(raw.opsForValue().get(other)).isEqualTo("keep");
        } finally {
            remote.setKeyPrefix(prefix);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"hash", "list", "set", "zset"})
    void collectionSurvivesBothAnOlderAndANewerScalarLoad(String key) throws Exception {
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var pending = CompletableFuture.supplyAsync(() -> cache.getOrSet(key, String.class, () -> {
            started.complete(null);
            release.orTimeout(5, TimeUnit.SECONDS).join();
            return "late";
        }));
        started.get(5, TimeUnit.SECONDS);
        try {
            switch (key) {
                case "hash" -> cache.hSet(key, "k", "v");
                case "list" -> cache.lPush(key, "v");
                case "set" -> cache.sAdd(key, "v");
                case "zset" -> cache.zAdd(key, "v", 1);
            }
        } finally {
            release.complete(null);
        }
        assertThat(pending.get(5, TimeUnit.SECONDS)).isEqualTo("late");
        var raw = new StringRedisTemplate(factory);
        assertThat(raw.type(prefix + key).code()).isEqualTo(key);
        assertThat(cache.getOrSet(key, String.class, () -> "later")).isEqualTo("later");
        assertThat(raw.type(prefix + key).code()).isEqualTo(key);
        assertThat(first.exists(key)).isFalse();
    }

    @Test
    void legacySetAndAsyncDoNotPublishUnverifiedCopies() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var writes = new AtomicInteger();
        var extension = new DefaultCacheManager(template) {
            @Override public void set(String key, Object value, Duration ttl) {
                writes.incrementAndGet();
                if (key.equals("fail")) throw new IllegalArgumentException("rejected");
                if (!key.equals("skip")) super.set(key, "wrapped-" + value, ttl);
            }
            @Override public CompletableFuture<Void> setAsync(String key, Object value) {
                super.set(key, value, Duration.ofMillis(300));
                return CompletableFuture.completedFuture(null);
            }
        };
        extension.setKeyPrefix(prefix);
        var manager = new MultiLevelCacheManager(first, extension);
        var events = mock(CacheInvalidationBroadcaster.class);
        manager.setInvalidationBroadcaster(events);
        first.set("k", "old");
        manager.set("k", "value");
        assertThat(first.exists("k")).isFalse();
        assertThat(manager.get("k", String.class)).contains("wrapped-value");
        verify(events).publishEvict("k");
        manager.set("skip", "value");
        assertThat(manager.get("skip", String.class)).isEmpty();
        assertThatThrownBy(() -> manager.set("fail", "value")).hasCauseInstanceOf(IllegalArgumentException.class);
        assertThat(manager.getOrSet("load", String.class, () -> "v")).isEqualTo("v");
        assertThat(manager.get("load", String.class)).contains("wrapped-v");
        assertThat(writes).hasValue(4);
        manager.setAsync("k", "brief").join();
        assertThat(first.exists("k")).isFalse();
        assertThat(remote.getWithTtl("k", String.class).ttlMillis()).isBetween(1L, 300L);
        assertThat(manager.get("k", String.class)).contains("brief");
        await().atMost(Duration.ofSeconds(3)).until(() -> !remote.exists("k"));
        assertThat(manager.get("k", String.class)).isEmpty();
    }

    @Test
    void customReadCannotBeBypassedByLocalHitsOrBackfill() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var extension = new DefaultCacheManager(template) {
            @Override public <T> java.util.Optional<T> get(String key, Class<T> type) {
                return key.equals("hidden") ? java.util.Optional.empty()
                        : java.util.Optional.of(type.cast("decoded"));
            }
        };
        extension.setKeyPrefix(prefix);
        var manager = new MultiLevelCacheManager(first, extension, config);
        remote.set("hidden", "raw");
        remote.set("shown", "raw");
        first.set("hidden", "previous");
        for (boolean writeBack : new boolean[]{true, false}) {
            config.setL1WriteBackEnabled(writeBack);
            assertThat(manager.get("hidden", String.class)).isEmpty();
            assertThat(manager.getAsync("shown", String.class).join()).contains("decoded");
            assertThat(manager.getOrSet("shown", String.class, () -> "unexpected")).isEqualTo("decoded");
            assertThat(first.exists("shown")).isFalse();
        }
        manager.set("shown", "new");
        assertThat(first.exists("shown")).isFalse();
        assertThat(manager.get("shown", String.class)).contains("decoded");
    }

    @Test
    void inheritedAsyncMutationsHonorLegacyOverrides() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var deleted = new AtomicInteger();
        class Legacy extends DefaultCacheManager {
            Legacy() { super(template); }
            @Override public boolean delete(String key) { deleted.incrementAndGet(); return false; }
            @Override public void set(String key, Object value) { super.set(key, "plain-" + value); }
            @Override public void set(String key, Object value, Duration ttl) {
                super.set(key, "timed-" + value, ttl);
            }
        }
        var extension = new Legacy() {};
        extension.setKeyPrefix(prefix);
        var manager = new MultiLevelCacheManager(first, extension);
        remote.set("preserved", "original");
        first.set("preserved", "original");
        assertThat(extension.deleteAsync("preserved").join()).isFalse();
        assertThat(manager.deleteAsync("preserved").join()).isFalse();
        assertThat(deleted).hasValue(2);
        assertThat(first.exists("preserved")).isFalse();
        assertThat(remote.get("preserved", String.class)).contains("original");

        extension.setAsync("k", "a").join();
        assertThat(remote.get("k", String.class)).contains("plain-a");
        first.set("k", "old");
        manager.setAsync("k", "b").join();
        assertThat(first.exists("k")).isFalse();
        assertThat(remote.get("k", String.class)).contains("timed-b");
        assertThat(remote.getExpire("k")).isPositive();
        assertThat(extension.getOrSet("auto", String.class, () -> "value")).isEqualTo("value");
        assertThat(remote.exists("auto")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conditionalExtensionProtectsPeerWritesAndOwnsConversion(boolean multi) {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var fills = new AtomicInteger();
        var extension = new DefaultCacheManager(template) {
            @Override public void set(String key, Object value, Duration ttl) {
                super.set(key, "explicit-" + value, ttl);
            }

            @Override public boolean fillIfAbsent(String key, Object value, Duration ttl) {
                fills.incrementAndGet();
                if (key.equals("deny")) return false;
                boolean stored = super.fillIfAbsent(key, "loaded-" + value, Duration.ofSeconds(5));
                if (key.equals("unknown")) throw new IllegalStateException("写入响应丢失");
                return stored;
            }
        };
        extension.setKeyPrefix(prefix);
        config.setNullCachingEnabled(true);
        CacheManager manager = multi ? new MultiLevelCacheManager(first, extension, config) : extension;
        var peerFactory = connection();
        try {
            var peer = backend(peerFactory, new RedisTemplate<>());
            for (String key : List.of("hash", "scalar")) {
                assertThat(manager.getOrSet(key, String.class, () -> {
                    if (key.equals("hash")) peer.hSet(key, "field", "new");
                    else peer.set(key, "new");
                    peer.expire(key, Duration.ofSeconds(45));
                    return "old";
                })).isEqualTo("old");
                assertThat(first.exists(key)).isFalse();
                assertThat(peer.getExpire(key)).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(45));
            }
            assertThat(peer.hGet("hash", "field", String.class)).contains("new");
            assertThat(manager.get("scalar", String.class)).contains("new");
            for (String key : List.of("ok", "deny", "unknown")) {
                assertThat(manager.getOrSet(key, String.class, () -> "value")).isEqualTo("value");
                assertThat(first.exists(key)).isFalse();
                if (key.equals("deny")) {
                    assertThat(peer.exists(key)).isFalse();
                } else {
                    assertThat(peer.get(key, String.class)).contains("loaded-value");
                    assertThat(peer.getExpire(key)).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(5));
                }
            }
            assertThat(manager.getOrSet("empty", String.class, () -> null)).isNull();
            assertThat(peer.exists("empty")).isFalse();
            manager.set("scalar", "replace", Duration.ofMinutes(1));
            assertThat(peer.get("scalar", String.class)).contains("explicit-replace");
            assertThat(fills).hasValue(5);
        } finally {
            peerFactory.destroy();
            // 本用例也使用普通连接直连单节点 Cluster，逐键清理跨槽数据。
            List.of("hash", "scalar", "ok", "deny", "unknown", "empty").forEach(remote::delete);
        }
    }

    @Test
    void plainOnlyExtensionRetainsOwnTtlAndRejectsExplicitExpiry() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var calls = new AtomicInteger();
        var extension = new DefaultCacheManager(template) {
            @Override public void set(String key, Object value) {
                calls.incrementAndGet();
                super.set(key, "wrapped-" + value, Duration.ofSeconds(2));
            }
        };
        extension.setKeyPrefix(prefix);
        var manager = new MultiLevelCacheManager(first, extension);
        manager.setAsync("k", "a").join();
        assertThat(calls).hasValue(1);
        assertThat(first.exists("k")).isFalse();
        assertThat(remote.getExpire("k")).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(2));
        assertThatThrownBy(() -> extension.setAsync("k", "b", Duration.ofSeconds(5)).join())
                .hasCauseInstanceOf(UnsupportedOperationException.class);
        assertThat(calls).hasValue(1);
        assertThat(remote.get("k", String.class)).contains("wrapped-a");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void typedFiltersCannotBeBypassedByObjectReads(boolean cacheNulls) throws Exception {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var extension = new DefaultCacheManager(template) {
            @Override public <T> java.util.Optional<T> get(String key, Class<T> type) {
                return type == String.class ? java.util.Optional.empty() : super.get(key, type);
            }
        };
        extension.setKeyPrefix(prefix);
        config.setNullCachingEnabled(cacheNulls);
        var manager = new MultiLevelCacheManager(first, extension, config);
        remote.set("protected", "secret");
        first.set("protected", "stale");
        assertThat(manager.get("protected", String.class)).isEmpty();
        assertThat(manager.getAsync("protected", String.class).join()).isEmpty();
        assertThat(manager.getOrSet("protected", String.class, () -> "filtered")).isEqualTo("filtered");
        assertThat(remote.get("protected", String.class)).contains("secret");
        if (cacheNulls) {
            remote.set("empty", MultiLevelCacheManager.NULL_SENTINEL);
            assertThat(manager.getOrSet("empty", String.class, () -> "unexpected")).isNull();
        }

        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var leader = new FutureTask<>(() -> manager.getOrSet("race", Object.class, () -> {
            entered.complete(null);
            release.join();
            return "original";
        }));
        var waiter = new FutureTask<>(() -> manager.getOrSet("race", String.class, () -> "filtered"));
        Thread.ofPlatform().daemon().start(leader);
        try {
            entered.get(3, TimeUnit.SECONDS);
            Thread waiting = Thread.ofPlatform().daemon().start(waiter);
            await().atMost(Duration.ofSeconds(3)).until(() -> waiting.getState() == Thread.State.WAITING);
        } finally {
            release.complete(null);
        }
        assertThat(leader.get(3, TimeUnit.SECONDS)).isEqualTo("original");
        assertThat(waiter.get(3, TimeUnit.SECONDS)).isEqualTo("filtered");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void standaloneFillPreservesStructuredKeysAndConcurrentValues(boolean timed) throws Exception {
        var reader = new StringRedisTemplate(factory);
        var ttl = Duration.ofSeconds(10);
        for (String key : List.of("hash", "list", "set", "zset")) {
            String full = prefix + key;
            switch (key) {
                case "hash" -> reader.opsForHash().put(full, "field", "v");
                case "list" -> reader.opsForList().leftPush(full, "v");
                case "set" -> reader.opsForSet().add(full, "v");
                case "zset" -> reader.opsForZSet().add(full, "v", 1);
            }
            reader.expire(full, ttl);
            byte[] previous = reader.dump(full);
            String value = timed ? remote.getOrSet(key, String.class, () -> "loaded", ttl)
                    : remote.getOrSet(key, String.class, () -> "loaded");
            assertThat(value).isEqualTo("loaded");
            assertThat(reader.dump(full)).isEqualTo(previous);
            assertThat(reader.getExpire(full, TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(ttl.toMillis());
        }
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var load = new FutureTask<>(() -> remote.getOrSet("key", String.class, () -> {
            entered.complete(null);
            release.join();
            return "old";
        }, ttl));
        Thread.ofPlatform().daemon().start(load);
        try {
            entered.get(3, TimeUnit.SECONDS);
            remote.set("key", "winner");
        } finally {
            release.complete(null);
        }
        assertThat(load.get(3, TimeUnit.SECONDS)).isEqualTo("old");
        assertThat(remote.get("key", String.class)).contains("winner");
        assertThat(remote.getOrSet("中文", String.class, () -> "值", ttl)).isEqualTo("值");
        assertThat(remote.get("中文", String.class)).contains("值");
        assertThat(remote.getExpire("中文")).isPositive().isLessThanOrEqualTo(ttl);
        assertThat(remote.getOrSet("empty", String.class, () -> null)).isNull();
        assertThat(remote.exists("empty")).isFalse();
    }

    @Test
    void healthCheckDoesNotOverwriteBusinessKeys() {
        var reader = new StringRedisTemplate(factory);
        String full = prefix + "health:check";
        reader.opsForHash().put(full, "field", "value");
        assertThat(remote.isAvailable()).isTrue();
        assertThat(reader.opsForHash().get(full, "field")).isEqualTo("value");
        reader.delete(full);
        remote.set("health:check", "business", Duration.ofSeconds(20));
        assertThat(java.util.stream.IntStream.range(0, 8).parallel().allMatch(i -> remote.isAvailable())).isTrue();
        assertThat(remote.get("health:check", String.class)).contains("business");
        assertThat(remote.getExpire("health:check")).isGreaterThan(Duration.ofSeconds(10));
        await().atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(remote.keys("*")).containsExactly("health:check"));
    }

    @Test
    void timedOnlyWriterNeverReceivesAnImplicitNullExpiry() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var writes = new AtomicInteger();
        class Timed extends DefaultCacheManager {
            Timed() { super(template); }
            @Override public void set(String key, Object value, Duration ttl) {
                writes.incrementAndGet();
                super.set(key, "converted-" + value, ttl);
            }
        }
        var extension = new Timed() {};
        extension.setKeyPrefix(prefix);
        assertThatThrownBy(() -> extension.setAsync("k", "v").join())
                .hasCauseInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> extension.setAsync("k", "v", null).join())
                .hasCauseInstanceOf(UnsupportedOperationException.class);
        assertThat(writes).hasValue(0);
        assertThat(remote.exists("k")).isFalse();
        var manager = new MultiLevelCacheManager(first, extension);
        manager.setAsync("k", "v").join();
        assertThat(remote.get("k", String.class)).contains("converted-v");
        assertThat(remote.getExpire("k")).isPositive();
        assertThat(first.exists("k")).isFalse();
        assertThat(writes).hasValue(1);
    }

    @Test
    void plainSyncExtensionOwnsDefaultLifetimeAndCannotBeBypassedByAutomaticFill() {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var calls = new AtomicInteger();
        var extension = new DefaultCacheManager(template) {
            @Override public void set(String key, Object value) {
                calls.incrementAndGet();
                super.set(key, "converted-" + value, Duration.ofSeconds(8));
            }
        };
        extension.setKeyPrefix(prefix);
        config.setNullCachingEnabled(true);
        var manager = new MultiLevelCacheManager(first, extension, config);
        first.set("k", "stale");
        manager.set("k", "v");
        assertThat(first.exists("k")).isFalse();
        assertThat(remote.get("k", String.class)).contains("converted-v");
        assertThat(remote.getExpire("k")).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(8));
        assertThatThrownBy(() -> manager.set("k", "b", Duration.ofSeconds(1)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(remote.get("k", String.class)).contains("converted-v");
        assertThat(manager.getOrSet("auto", String.class, () -> "result")).isEqualTo("result");
        assertThat(manager.getOrSet("nothing", String.class, () -> null)).isNull();
        assertThat(remote.exists("auto")).isFalse();
        assertThat(remote.exists("nothing")).isFalse();
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void springProxyCannotBeBypassedBySnapshotsOrInheritedAsyncMethods(boolean useClass) {
        var factory = new org.springframework.aop.framework.ProxyFactory(remote);
        factory.setProxyTargetClass(useClass);
        var denied = new AtomicInteger();
        factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
            switch (invocation.getMethod().getName()) {
                case "get": return java.util.Optional.empty();
                case "set": throw new IllegalStateException("denied");
                case "delete":
                    denied.incrementAndGet();
                    return false;
                default: return invocation.proceed();
            }
        });
        remote.set("p", "secret");
        first.set("p", "stale");
        var manager = new MultiLevelCacheManager(first, (CacheManager) factory.getProxy());
        var events = mock(CacheInvalidationBroadcaster.class);
        manager.setInvalidationBroadcaster(events);
        assertThat(manager.get("p", String.class)).isEmpty();
        assertThat(manager.getAsync("p", String.class).join()).isEmpty();
        assertThat(manager.getOrSet("p", String.class, () -> "filtered")).isEqualTo("filtered");
        assertThat(manager.deleteAsync("p").join()).isFalse();
        assertThat(denied).hasValue(1);
        verify(events).publishEvict("p");
        assertThatThrownBy(() -> manager.setAsync("p", "new").join()).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(first.exists("p")).isFalse();
        assertThat(remote.get("p", String.class)).contains("secret");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inheritedBulkDeleteHonoursVetoAndNeverDeletesReplacement(boolean multiLevel) {
        var template = new RedisTemplate<String, Object>();
        backend(factory, template);
        var calls = new java.util.ArrayList<String>();
        var extension = new DefaultCacheManager(template) {
            @Override public boolean delete(String key) {
                calls.add(key);
                if ("deny".equals(key)) return false;
                if ("error".equals(key)) throw new IllegalStateException("failed");
                boolean result = super.delete(key);
                if (result) remote.set(key, "replacement");
                return result;
            }
        };
        extension.setKeyPrefix(prefix);
        remote.set("allow", "old");
        remote.set("deny", "old");
        remote.set("error", "old");
        CacheManager manager = multiLevel ? new MultiLevelCacheManager(first, extension) : extension;
        assertThat(manager.delete(List.of("allow", "deny", "allow", "error", "absent"))).isOne();
        assertThat(calls).containsExactly("allow", "deny", "error", "absent");
        assertThat(remote.get("allow", String.class)).contains("replacement");
        assertThat(remote.get("deny", String.class)).contains("old");
        assertThat(remote.get("error", String.class)).contains("old");
    }
}
