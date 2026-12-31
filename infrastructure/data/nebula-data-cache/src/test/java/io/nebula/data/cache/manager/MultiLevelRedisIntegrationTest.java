package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager;
import io.nebula.data.cache.sync.CacheInvalidationBroadcaster;
import io.nebula.data.cache.sync.RedisCacheInvalidationBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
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
            assertThat(writer.deleteAsync("delete").join()).isTrue();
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
}
