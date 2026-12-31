package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager;
import io.nebula.data.cache.sync.RedisCacheInvalidationBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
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
import static org.awaitility.Awaitility.await;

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
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("NEBULA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new GenericJacksonJsonRedisSerializer(JsonMapper.builder().build()));
        template.afterPropertiesSet();
        remote = new DefaultCacheManager(template);
        remote.setKeyPrefix(prefix);
        cache = new MultiLevelCacheManager(first, remote, config);
    }

    @AfterEach
    void close() {
        first.destroy();
        second.destroy();
        remote.clear();
        factory.destroy();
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
