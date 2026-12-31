package io.nebula.data.cache.manager.impl;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.nebula.data.cache.manager.AsyncTtlCache;
import io.nebula.data.cache.manager.CacheManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 基于Redis的缓存管理器默认实现
 */
@Slf4j
@RequiredArgsConstructor
public class DefaultCacheManager implements CacheManager, AsyncTtlCache {
    
    private final RedisTemplate<String, Object> redisTemplate;
    private static final String CACHE_NAME = "DefaultCache";
    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    
    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder evictionCount = new LongAdder();

    /**
     * 缓存 key 前缀(命名空间)。所有 key 统一加此前缀存储，使 clear()/getSize() 能按前缀圈定范围，
     * 避免 KEYS "*" 误删/统计同库其他业务数据。由 CacheProperties.redis.keyPrefix 注入。
     */
    private volatile String keyPrefix = "nebula:cache:";
    private static final long SCAN_COUNT = 500;

    public void setKeyPrefix(String keyPrefix) {
        if (keyPrefix != null) {
            this.keyPrefix = keyPrefix;
        }
    }

    private String buildKey(String key) {
        return keyPrefix + key;
    }

    /**
     * 用 SCAN 游标(非阻塞)收集匹配 pattern 的 key，替代阻塞且危险的 KEYS。
     */
    private Set<String> scanKeys(String prefix, String pattern, boolean strict) {
        StringBuilder match = new StringBuilder();
        for (int i = 0; i < prefix.length(); i++) {
            char ch = prefix.charAt(i);
            if ("\\*?[]".indexOf(ch) >= 0) match.append('\\');
            match.append(ch);
        }
        Set<String> result = new HashSet<>();
        ScanOptions options = ScanOptions.scanOptions().match(match.append(pattern).toString()).count(SCAN_COUNT).build();
        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                if (key.startsWith(prefix)) {
                    result.add(key);
                } else if (strict) {
                    throw new IllegalStateException("Redis SCAN 返回了缓存前缀以外的键");
                }
            }
        } catch (RuntimeException e) {
            if (strict) throw e;
            log.error("SCAN 失败: pattern={}", match, e);
        }
        return result;
    }

    @Override
    public void set(String key, Object value) {
        try {
            redisTemplate.opsForValue().set(buildKey(key), value);
            log.debug("设置缓存: key={}", key);
        } catch (Exception e) {
            log.error("设置缓存失败: key={}", key, e);
        }
    }
    
    @Override
    public void set(String key, Object value, Duration duration) {
        try {
            redisTemplate.opsForValue().set(buildKey(key), value, duration);
            log.debug("设置缓存（带过期时间）: key={}, duration={}", key, duration);
        } catch (Exception e) {
            log.error("设置缓存失败: key={}, duration={}", key, duration, e);
        }
    }
    
    public void set(String key, Object value, long timeout, TimeUnit unit) {
        try {
            redisTemplate.opsForValue().set(buildKey(key), value, timeout, unit);
            log.debug("设置缓存（带过期时间）: key={}, timeout={}, unit={}", key, timeout, unit);
        } catch (Exception e) {
            log.error("设置缓存失败: key={}, timeout={}, unit={}", key, timeout, unit, e);
        }
    }
    
    private static final DefaultRedisScript<List> VALUE_AND_TTL = new DefaultRedisScript<>("""
            local value = redis.call('GET', KEYS[1])
            if not value then return {} end
            return {value, redis.call('PTTL', KEYS[1])}
            """, List.class);

    /** PTTL 为 -1 表示永久，其他非正值都不能用于回填。 */
    public record Snapshot<T>(Optional<T> value, long ttlMillis) {}

    public <T> Snapshot<T> getWithTtl(String key, Class<T> type) {
        try {
            return readSnapshot(key, type, false);
        } catch (Exception e) {
            log.debug("无法原子读取缓存期限，仅返回普通读取结果: key={}", key, e);
            return new Snapshot<>(get(key, type), -2);
        }
    }

    /** 仅供回源失败后的复查使用，只有明确不存在的键才能返回空值。 */
    public <T> Snapshot<T> getWithTtlConfirmed(String key, Class<T> type) {
        return readSnapshot(key, type, true);
    }

    private <T> Snapshot<T> readSnapshot(String key, Class<T> type, boolean strict) {
        List<?> result;
        try {
            result = redisTemplate.execute(VALUE_AND_TTL, List.of(buildKey(key)));
        } catch (RuntimeException failure) {
            if (!strict || failure instanceof SerializationException) {
                throw failure;
            }
            // 允许不支持脚本的后端直接 GET。没有可靠期限时只返回结果，不回填本地。
            try {
                return new Snapshot<>(readConfirmed(key, type), -2);
            } catch (RuntimeException fallback) {
                if (failure != fallback) {
                    fallback.addSuppressed(failure);
                }
                throw fallback;
            }
        }
        if (result != null && result.isEmpty()) {
            missCount.increment();
            return new Snapshot<>(Optional.empty(), -2);
        }
        if (result == null || result.size() != 2 || !(result.get(1) instanceof Long ttl) || ttl < -1) {
            throw new IllegalStateException("Redis 未确认缓存值及期限");
        }
        Optional<T> value = convert(key, result.get(0), type);
        if (strict && value.isEmpty()) {
            throw new IllegalStateException("Redis 缓存值无法转换为目标类型");
        }
        return new Snapshot<>(value, ttl);
    }

    @SuppressWarnings("unchecked")
    private <T> Optional<T> readConfirmed(String key, Class<T> type) {
        var serializer = (RedisSerializer<String>) redisTemplate.getKeySerializer();
        byte[] rawKey = serializer.serialize(buildKey(key));
        // 必须区分 Redis 返回空字节指针与反序列化为 null，排队中的命令也不能作为未命中。
        Optional<T> result = redisTemplate.execute((RedisCallback<Optional<T>>) connection -> {
            if (connection.isPipelined() || connection.isQueueing()) {
                throw new IllegalStateException("Redis 未确认读取结果");
            }
            byte[] raw = connection.stringCommands().get(rawKey);
            if (raw == null) {
                missCount.increment();
                return Optional.empty();
            }
            Object value = redisTemplate.getValueSerializer().deserialize(raw);
            return Optional.of(convert(key, value, type)
                    .orElseThrow(() -> new IllegalStateException("Redis 缓存值无法转换为目标类型")));
        });
        return Objects.requireNonNull(result, "Redis 未确认读取结果");
    }

    private <T> Optional<T> convert(String key, Object value, Class<T> type) {
        if (value == null) {
            missCount.increment();
            return Optional.empty();
        }
        hitCount.increment();
        if (type.isInstance(value)) {
            return Optional.of(type.cast(value));
        }
        if (value instanceof Map) {
            try {
                return Optional.ofNullable(objectMapper.convertValue(value, type));
            } catch (IllegalArgumentException ex) {
                log.warn("缓存值转换失败: key={}, expected={}, actual={}",
                        key, type.getSimpleName(), value.getClass().getSimpleName());
                return Optional.empty();
            }
        }
        log.warn("缓存值类型不匹配: key={}, expected={}, actual={}",
                key, type.getSimpleName(), value.getClass().getSimpleName());
        return Optional.empty();
    }

    @Override
    public <T> Optional<T> get(String key, Class<T> type) {
        try {
            return convert(key, redisTemplate.opsForValue().get(buildKey(key)), type);
        } catch (Exception e) {
            missCount.increment();
            try {
                StringRedisSerializer keySerializer = (StringRedisSerializer) redisTemplate.getKeySerializer();
                byte[] rawKey = keySerializer.serialize(buildKey(key));
                byte[] rawValue = redisTemplate.execute((RedisCallback<byte[]>) connection -> connection.stringCommands().get(rawKey));
                if (rawValue != null) {
                    T converted = objectMapper.readValue(rawValue, type);
                    return Optional.of(converted);
                }
            } catch (Exception ex) {
                log.error("获取缓存失败: key={}", key, e);
            }
            return Optional.empty();
        }
    }
    
    
    @Override
    public <T> T get(String key, Class<T> type, T defaultValue) {
        return get(key, type).orElse(defaultValue);
    }
    
    @Override
    public <T> T getOrSet(String key, Class<T> type, Supplier<T> supplier) {
        return loadIfAbsent(key, type, supplier, null);
    }

    @Override
    public <T> T getOrSet(String key, Class<T> type, Supplier<T> supplier, Duration duration) {
        return loadIfAbsent(key, type, supplier, duration);
    }

    private <T> T loadIfAbsent(String key, Class<T> type, Supplier<T> supplier, Duration duration) {
        Optional<T> cached = get(key, type);
        if (cached.isPresent()) {
            return cached.get();
        }
        T value = supplier.get();
        if (value != null && RedisCacheMethods.of(this).conditionalFill) {
            try {
                fillIfAbsent(key, value, duration);
            } catch (RuntimeException failure) {
                log.warn("回源结果未写入缓存: key={}", key, failure);
            }
        }
        return value;
    }

    @Override
    public boolean delete(String key) {
        try {
            return deleteConfirmed(key);
        } catch (Exception e) {
            log.error("删除缓存失败: key={}", key, e);
            return false;
        }
    }
    
    public boolean deleteConfirmed(String key) {
        Boolean deleted = redisTemplate.delete(buildKey(key));
        if (deleted == null) {
            throw new IllegalStateException("Redis 未确认删除结果");
        }
        if (deleted) {
            evictionCount.increment();
            log.debug("删除缓存: key={}", key);
        }
        return deleted;
    }

    @Override
    public long delete(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        
        RedisCacheMethods methods = RedisCacheMethods.of(this);
        if (methods.customDelete) {
            long count = 0;
            for (String key : new LinkedHashSet<>(keys)) {
                try {
                    if (methods.confirmedDelete ? deleteConfirmed(key) : delete(key)) {
                        count++;
                    }
                } catch (RuntimeException failure) {
                    log.error("批量删除缓存时单键失败: key={}", key, failure);
                }
            }
            return count;
        }
        try {
            List<String> prefixed = keys.stream().map(this::buildKey).collect(Collectors.toList());
            Long result = redisTemplate.delete(prefixed);
            long deleted = result != null ? result : 0;
            if (deleted > 0) {
                evictionCount.add(deleted);
                log.debug("批量删除缓存: keys={}, deleted={}", keys.size(), deleted);
            }
            return deleted;
        } catch (Exception e) {
            log.error("批量删除缓存失败: keys={}", keys.size(), e);
            return 0;
        }
    }
    
    @Override
    public boolean exists(String key) {
        try {
            Boolean result = redisTemplate.hasKey(buildKey(key));
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("检查缓存存在性失败: key={}", key, e);
            return false;
        }
    }
    
    @Override
    public boolean expire(String key, Duration duration) {
        try {
            Boolean result = redisTemplate.expire(buildKey(key), duration);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("设置缓存过期时间失败: key={}, duration={}", key, duration, e);
            return false;
        }
    }
    
    @Override
    public Duration getExpire(String key) {
        try {
            Long seconds = redisTemplate.getExpire(buildKey(key));
            if (seconds != null) {
                return Duration.ofSeconds(seconds);
            }
            return Duration.ofSeconds(-1);
        } catch (Exception e) {
            log.error("获取缓存过期时间失败: key={}", key, e);
            return Duration.ofSeconds(-1);
        }
    }
    
    @Override
    public boolean persist(String key) {
        try {
            Boolean result = redisTemplate.persist(buildKey(key));
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("移除缓存过期时间失败: key={}", key, e);
            return false;
        }
    }
    
    @Override
    public long increment(String key) {
        return increment(key, 1);
    }
    
    @Override
    public long increment(String key, long delta) {
        try {
            Long result = redisTemplate.opsForValue().increment(buildKey(key), delta);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("递增操作失败: key={}, delta={}", key, delta, e);
            return 0;
        }
    }
    
    @Override
    public long decrement(String key) {
        return decrement(key, 1);
    }
    
    @Override
    public long decrement(String key, long delta) {
        try {
            Long result = redisTemplate.opsForValue().decrement(buildKey(key), delta);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("递减操作失败: key={}, delta={}", key, delta, e);
            return 0;
        }
    }
    
    @Override
    public void hSet(String key, String field, Object value) {
        try {
            redisTemplate.opsForHash().put(buildKey(key), field, value);
            log.debug("设置Hash缓存: key={}, field={}", key, field);
        } catch (Exception e) {
            log.error("设置Hash缓存失败: key={}, field={}", key, field, e);
        }
    }
    
    @Override
    public void hMSet(String key, Map<String, Object> fields) {
        try {
            redisTemplate.opsForHash().putAll(buildKey(key), fields);
            log.debug("批量设置Hash缓存: key={}, fields={}", key, fields.size());
        } catch (Exception e) {
            log.error("批量设置Hash缓存失败: key={}, fields={}", key, fields.size(), e);
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> Optional<T> hGet(String key, String field, Class<T> type) {
        try {
            Object value = redisTemplate.opsForHash().get(buildKey(key), field);
            if (value != null && type.isInstance(value)) {
                return Optional.of((T) value);
            }
            return Optional.empty();
        } catch (Exception e) {
            log.error("获取Hash缓存失败: key={}, field={}", key, field, e);
            return Optional.empty();
        }
    }
    
    @Override
    public Map<String, Object> hGetAll(String key) {
        try {
            Map<Object, Object> result = redisTemplate.opsForHash().entries(buildKey(key));
            return result.entrySet().stream()
                    .collect(Collectors.toMap(
                            entry -> entry.getKey().toString(),
                            Map.Entry::getValue
                    ));
        } catch (Exception e) {
            log.error("获取Hash所有字段失败: key={}", key, e);
            return new HashMap<>();
        }
    }
    
    @Override
    public long hDelete(String key, String... fields) {
        try {
            Long result = redisTemplate.opsForHash().delete(buildKey(key), (Object[]) fields);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("删除Hash字段失败: key={}, fields={}", key, Arrays.toString(fields), e);
            return 0;
        }
    }
    
    @Override
    public boolean hExists(String key, String field) {
        try {
            Boolean result = redisTemplate.opsForHash().hasKey(buildKey(key), field);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("检查Hash字段存在性失败: key={}, field={}", key, field, e);
            return false;
        }
    }
    
    @Override
    public long hLen(String key) {
        try {
            Long result = redisTemplate.opsForHash().size(buildKey(key));
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("获取Hash长度失败: key={}", key, e);
            return 0;
        }
    }
    
    @Override
    public Set<String> hKeys(String key) {
        try {
            Set<Object> keys = redisTemplate.opsForHash().keys(buildKey(key));
            return keys.stream()
                    .map(Object::toString)
                    .collect(Collectors.toSet());
        } catch (Exception e) {
            log.error("获取Hash所有键失败: key={}", key, e);
            return new HashSet<>();
        }
    }
    
    @Override
    public long hIncrement(String key, String field, long delta) {
        try {
            Long result = redisTemplate.opsForHash().increment(buildKey(key), field, delta);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("Hash字段递增失败: key={}, field={}, delta={}", key, field, delta, e);
            return 0;
        }
    }
    
    @Override
    public long lPush(String key, Object... values) {
        try {
            Long result = redisTemplate.opsForList().leftPushAll(buildKey(key), values);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("List左推入失败: key={}, count={}", key, values.length, e);
            return 0;
        }
    }
    
    @Override
    public long rPush(String key, Object... values) {
        try {
            Long result = redisTemplate.opsForList().rightPushAll(buildKey(key), values);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("List右推入失败: key={}, count={}", key, values.length, e);
            return 0;
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> Optional<T> lPop(String key, Class<T> type) {
        try {
            Object value = redisTemplate.opsForList().leftPop(buildKey(key));
            if (value != null && type.isInstance(value)) {
                return Optional.of((T) value);
            }
            return Optional.empty();
        } catch (Exception e) {
            log.error("List左弹出失败: key={}", key, e);
            return Optional.empty();
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> Optional<T> rPop(String key, Class<T> type) {
        try {
            Object value = redisTemplate.opsForList().rightPop(buildKey(key));
            if (value != null && type.isInstance(value)) {
                return Optional.of((T) value);
            }
            return Optional.empty();
        } catch (Exception e) {
            log.error("List右弹出失败: key={}", key, e);
            return Optional.empty();
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> lRange(String key, long start, long end, Class<T> type) {
        try {
            List<Object> values = redisTemplate.opsForList().range(buildKey(key), start, end);
            if (values != null) {
                return values.stream()
                        .filter(type::isInstance)
                        .map(value -> (T) value)
                        .collect(Collectors.toList());
            }
            return new ArrayList<>();
        } catch (Exception e) {
            log.error("List范围查询失败: key={}, start={}, end={}", key, start, end, e);
            return new ArrayList<>();
        }
    }
    
    @Override
    public long lLen(String key) {
        try {
            Long result = redisTemplate.opsForList().size(buildKey(key));
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("获取List长度失败: key={}", key, e);
            return 0;
        }
    }
    
    @Override
    public long sAdd(String key, Object... values) {
        try {
            Long result = redisTemplate.opsForSet().add(buildKey(key), values);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("Set添加元素失败: key={}, count={}", key, values.length, e);
            return 0;
        }
    }
    
    @Override
    public long sRem(String key, Object... values) {
        try {
            Long result = redisTemplate.opsForSet().remove(buildKey(key), values);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("Set移除元素失败: key={}, count={}", key, values.length, e);
            return 0;
        }
    }
    
    @Override
    public boolean sIsMember(String key, Object value) {
        try {
            Boolean result = redisTemplate.opsForSet().isMember(buildKey(key), value);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("检查Set成员失败: key={}", key, e);
            return false;
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> Set<T> sMembers(String key, Class<T> type) {
        try {
            Set<Object> members = redisTemplate.opsForSet().members(buildKey(key));
            if (members != null) {
                return members.stream()
                        .filter(type::isInstance)
                        .map(member -> (T) member)
                        .collect(Collectors.toSet());
            }
            return new HashSet<>();
        } catch (Exception e) {
            log.error("获取Set所有成员失败: key={}", key, e);
            return new HashSet<>();
        }
    }
    
    @Override
    public long sCard(String key) {
        try {
            Long result = redisTemplate.opsForSet().size(buildKey(key));
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("获取Set大小失败: key={}", key, e);
            return 0;
        }
    }
    
    @Override
    public boolean zAdd(String key, Object value, double score) {
        try {
            Boolean result = redisTemplate.opsForZSet().add(buildKey(key), value, score);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("ZSet添加元素失败: key={}, value={}, score={}", key, value, score, e);
            return false;
        }
    }
    
    @Override
    public long zAdd(String key, Map<Object, Double> values) {
        try {
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<Object>> tuples = 
                    values.entrySet().stream()
                            .map(entry -> new org.springframework.data.redis.core.DefaultTypedTuple<>(
                                    entry.getKey(), entry.getValue()))
                            .collect(Collectors.toSet());
            Long result = redisTemplate.opsForZSet().add(buildKey(key), tuples);
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("ZSet批量添加元素失败: key={}, count={}", key, values.size(), e);
            return 0;
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> zRange(String key, long start, long end, Class<T> type) {
        try {
            Set<Object> values = redisTemplate.opsForZSet().range(buildKey(key), start, end);
            if (values != null) {
                return values.stream()
                        .filter(type::isInstance)
                        .map(value -> (T) value)
                        .collect(Collectors.toList());
            }
            return new ArrayList<>();
        } catch (Exception e) {
            log.error("ZSet范围查询失败: key={}, start={}, end={}", key, start, end, e);
            return new ArrayList<>();
        }
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> zRangeByScore(String key, double minScore, double maxScore, Class<T> type) {
        try {
            Set<Object> values = redisTemplate.opsForZSet().rangeByScore(buildKey(key), minScore, maxScore);
            if (values != null) {
                return values.stream()
                        .filter(type::isInstance)
                        .map(value -> (T) value)
                        .collect(Collectors.toList());
            }
            return new ArrayList<>();
        } catch (Exception e) {
            log.error("ZSet按分数范围查询失败: key={}, minScore={}, maxScore={}", key, minScore, maxScore, e);
            return new ArrayList<>();
        }
    }
    
    @Override
    public Long zRank(String key, Object value) {
        try {
            return redisTemplate.opsForZSet().rank(buildKey(key), value);
        } catch (Exception e) {
            log.error("获取ZSet排名失败: key={}, value={}", key, value, e);
            return null;
        }
    }
    
    @Override
    public Double zScore(String key, Object value) {
        try {
            return redisTemplate.opsForZSet().score(buildKey(key), value);
        } catch (Exception e) {
            log.error("获取ZSet分数失败: key={}, value={}", key, value, e);
            return null;
        }
    }
    
    @Override
    public long zCard(String key) {
        try {
            Long result = redisTemplate.opsForZSet().size(buildKey(key));
            return result != null ? result : 0;
        } catch (Exception e) {
            log.error("获取ZSet大小失败: key={}", key, e);
            return 0;
        }
    }
    
    @Override
    public Set<String> keys(String pattern) {
        // 用 SCAN 游标替代阻塞的 KEYS；在缓存前缀命名空间内匹配调用方 pattern
        String prefix = keyPrefix;
        Set<String> raw = scanKeys(prefix, pattern, false);
        // 返回给调用方时剥去前缀，保持对外 key 视图一致
        Set<String> result = new HashSet<>(raw.size());
        for (String k : raw) {
            result.add(k.substring(prefix.length()));
        }
        return result;
    }

    @Override
    public Set<String> scan(String pattern, long count) {
        return keys(pattern);
    }
    
    @Override
    public CompletableFuture<Void> setAsync(String key, Object value) {
        RedisCacheMethods methods = RedisCacheMethods.of(this);
        if (methods.plainOverride && !methods.customAsyncTtl) {
            return CompletableFuture.runAsync(() -> set(key, value));
        }
        return setAsync(key, value, null);
    }

    @Override
    public CompletableFuture<Void> setAsync(String key, Object value, Duration ttl) {
        RedisCacheMethods methods = RedisCacheMethods.of(this);
        if (ttl == null && methods.plainOverride) {
            return CompletableFuture.runAsync(() -> set(key, value));
        }
        if (methods.timedOverride) {
            if (ttl == null) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException("旧缓存扩展不支持无期限写入"));
            }
            return CompletableFuture.runAsync(() -> set(key, value, ttl));
        }
        if (methods.plainOverride) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("旧缓存扩展不支持指定写入期限"));
        }
        return CompletableFuture.runAsync(() -> setConfirmed(key, value, ttl));
    }

    /** 仅用于未命中后的自动回填，不能覆盖期间出现的其他值或结构化数据。 */
    public boolean fillIfAbsent(String key, Object value, Duration ttl) {
        String physical = buildKey(key);
        var ops = redisTemplate.opsForValue();
        Boolean result = ttl == null ? ops.setIfAbsent(physical, value) : ops.setIfAbsent(physical, value, ttl);
        if (result == null) throw new IllegalStateException("Redis 未确认缓存回填结果");
        return result;
    }

    /** 多级缓存和异步写入需要明确的 SET 结果，普通同步入口仍保留原有容错行为。 */
    public void setConfirmed(String key, Object value, Duration ttl) {
        Boolean written = redisTemplate.opsForValue().set(buildKey(key), value,
                spec -> {
                    spec.always();
                    if (ttl != null) {
                        spec.expire(ttl);
                    }
                });
        if (!Boolean.TRUE.equals(written)) {
            throw new IllegalStateException("Redis 未确认写入结果");
        }
    }

    @Override
    public <T> CompletableFuture<Optional<T>> getAsync(String key, Class<T> type) {
        return CompletableFuture.supplyAsync(() -> get(key, type));
    }
    
    @Override
    public CompletableFuture<Boolean> deleteAsync(String key) {
        return CompletableFuture.supplyAsync(() ->
                RedisCacheMethods.of(this).confirmedDelete ? deleteConfirmed(key) : delete(key));
    }
    
    @Override
    public void clear() {
        String prefix = keyPrefix;
        if (prefix.isBlank()) {
            log.error("未配置缓存 key 前缀，clear() 拒绝执行以避免误删同库其他业务数据");
            return;
        }
        // 严格扫描完成后才允许删除，避免把部分结果当作清空成功。
        Set<String> keys = scanKeys(prefix, "*", true);
        if (keys.isEmpty()) return;
        Long deleted = redisTemplate.delete(keys);
        if (deleted == null) throw new IllegalStateException("Redis 未确认清空结果");
        evictionCount.add(deleted);
        log.info("清空缓存(前缀 {}): count={}", prefix, deleted);
    }

    @Override
    public CacheStats getStats() {
        return new DefaultCacheStats();
    }
    
    @Override
    public String getName() {
        return CACHE_NAME;
    }
    
    @Override
    public boolean isAvailable() {
        try {
            String probe = buildKey("health:check:" + UUID.randomUUID());
            return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(probe, "ok", Duration.ofSeconds(1)));
        } catch (Exception e) {
            log.error("缓存不可用", e);
            return false;
        }
    }
    
    /**
     * 默认缓存统计实现
     */
    private class DefaultCacheStats implements CacheStats {
        
        @Override
        public long getHitCount() {
            return hitCount.sum();
        }
        
        @Override
        public long getMissCount() {
            return missCount.sum();
        }
        
        @Override
        public double getHitRate() {
            long h = hitCount.sum();
            long total = h + missCount.sum();
            return total > 0 ? (double) h / total : 0.0;
        }
        
        @Override
        public long getSize() {
            try {
                // 仅统计本缓存前缀命名空间, 用 SCAN 而非阻塞 KEYS
                return scanKeys(keyPrefix, "*", false).size();
            } catch (Exception e) {
                log.error("获取缓存大小失败", e);
                return 0;
            }
        }
        
        @Override
        public long getEvictionCount() {
            return evictionCount.sum();
        }
    }
}
