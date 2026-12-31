package io.nebula.data.cache.manager.impl;

import io.nebula.data.cache.manager.CacheManager;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 本地缓存管理器
 * 基于内存的本地缓存实现，适合作为L1缓存使用
 * 
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
public class LocalCacheManager implements CacheManager {
    
    private final ConcurrentHashMap<String, CacheEntry> cache;
    private final LocalCacheConfig config;
    private final ReentrantLock mutations = new ReentrantLock();
    private final LruIndex recency;
    private final LinkedHashSet<CacheEntry> fifo = new LinkedHashSet<>();
    private final NavigableMap<Long, LinkedHashSet<CacheEntry>> frequencies = new TreeMap<>();
    private final ScheduledExecutorService cleanupExecutor;
    
    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder evictionCount = new LongAdder();
    
    public LocalCacheManager() {
        this(LocalCacheConfig.defaultConfig());
    }
    
    public LocalCacheManager(LocalCacheConfig config) {
        this.config = config;
        this.cache = new ConcurrentHashMap<>(config.getInitialCapacity());
        this.recency = config.getEvictionPolicy() == EvictionPolicy.LRU ? new LruIndex() : null;
        
        // 启动清理任务
        this.cleanupExecutor = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "LocalCache-Cleanup");
            t.setDaemon(true);
            return t;
        });
        
        this.cleanupExecutor.scheduleWithFixedDelay(
                this::cleanupExpired,
                config.getCleanupInterval().toMillis(),
                config.getCleanupInterval().toMillis(),
                TimeUnit.MILLISECONDS
        );
        
        log.info("LocalCacheManager initialized with max size: {}", config.getMaxSize());
    }
    
    @Override
    public void set(String key, Object value) {
        set(key, value, config.getDefaultTtl());
    }
    
    @Override
    public void set(String key, Object value, Duration duration) {
        if (key == null || value == null) {
            return;
        }
        
        if (config.getMaxSize() <= 0) {
            return;
        }
        try {
            CacheEntry entry = new CacheEntry(key, value, duration);
            mutations.lock();
            try {
                CacheEntry previous = cache.get(key);
                if (previous != null) {
                    unindex(previous);
                } else if (cache.size() >= config.getMaxSize()) {
                    evictOne();
                }
                index(entry);
                cache.put(key, entry);
            } finally {
                mutations.unlock();
            }
            log.debug("Set local cache key: {} with TTL: {}", key, duration);
        } catch (Exception e) {
            log.error("Error setting local cache key: {}", key, e);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Optional<T> get(String key, Class<T> type) {
        if (key == null) {
            return Optional.empty();
        }
        
        try {
            // 读前取候选序号，命中后发布。只有执行时间重叠的调用才可能使用相同序号。
            long sequence = recency == null ? 0 : recency.clock.candidate();
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                missCount.increment();
                return Optional.empty();
            }
            
            if (entry.isExpired()) {
                removeExpired(entry);
                missCount.increment();
                return Optional.empty();
            }
            
            hitCount.increment();
            recordHit(entry, sequence);
            
            Object value = entry.value;
            if (value != null && type.isAssignableFrom(value.getClass())) {
                return Optional.of((T) value);
            } else {
                log.warn("Type mismatch for cache key: {}, expected: {}, actual: {}", 
                        key, type.getName(), value != null ? value.getClass().getName() : "null");
                missCount.increment();
                return Optional.empty();
            }
            
        } catch (Exception e) {
            log.error("Error getting local cache key: {}", key, e);
            missCount.increment();
            return Optional.empty();
        }
    }
    
    @Override
    public <T> T get(String key, Class<T> type, T defaultValue) {
        return get(key, type).orElse(defaultValue);
    }
    
    @Override
    public <T> T getOrSet(String key, Class<T> type, Supplier<T> supplier) {
        return getOrSet(key, type, supplier, config.getDefaultTtl());
    }
    
    @Override
    public <T> T getOrSet(String key, Class<T> type, Supplier<T> supplier, Duration duration) {
        Optional<T> cached = get(key, type);
        if (cached.isPresent()) {
            return cached.get();
        }
        
        T value = supplier.get();
        if (value != null) {
            set(key, value, duration);
        }
        
        return value;
    }
    
    @Override
    public boolean delete(String key) {
        if (key == null) {
            return false;
        }
        
        try {
            CacheEntry removed;
            mutations.lock();
            try {
                removed = cache.remove(key);
                if (removed != null) {
                    unindex(removed);
                }
            } finally {
                mutations.unlock();
            }
            boolean result = removed != null;
            log.debug("Deleted local cache key: {}, existed: {}", key, result);
            return result;
        } catch (Exception e) {
            log.error("Error deleting local cache key: {}", key, e);
            return false;
        }
    }
    
    @Override
    public long delete(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        
        long count = 0;
        for (String key : keys) {
            if (delete(key)) {
                count++;
            }
        }
        return count;
    }
    
    @Override
    public boolean exists(String key) {
        if (key == null) {
            return false;
        }
        
        try {
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                return false;
            }
            
            if (entry.isExpired()) {
                removeExpired(entry);
                return false;
            }
            
            return true;
        } catch (Exception e) {
            log.error("Error checking existence of local cache key: {}", key, e);
            return false;
        }
    }
    
    @Override
    public boolean expire(String key, Duration duration) {
        if (key == null || duration == null) {
            return false;
        }
        
        return updateExpiry(key, duration);
    }

    @Override
    public Duration getExpire(String key) {
        CacheEntry entry = key == null ? null : cache.get(key);
        Instant deadline = entry == null ? null : entry.expireTime;
        Instant now = Instant.now();
        return deadline == null || deadline.isBefore(now)
                ? Duration.ofSeconds(-1) : Duration.between(now, deadline);
    }

    @Override
    public boolean persist(String key) {
        return key != null && updateExpiry(key, null);
    }

    private boolean updateExpiry(String key, Duration duration) {
        mutations.lock();
        try {
            CacheEntry entry = cache.get(key);
            if (entry == null || entry.isExpired()) {
                return false;
            }
            entry.expireTime = duration == null ? null : Instant.now().plus(duration);
            return true;
        } catch (RuntimeException failure) {
            log.error("Error setting expiration for local cache key: {}", key, failure);
            return false;
        } finally {
            mutations.unlock();
        }
    }

    // ========== 本地缓存不支持的复杂操作 ==========
    
    @Override
    public long increment(String key) {
        throw new UnsupportedOperationException("Local cache does not support increment operation");
    }
    
    @Override
    public long increment(String key, long delta) {
        throw new UnsupportedOperationException("Local cache does not support increment operation");
    }
    
    @Override
    public long decrement(String key) {
        throw new UnsupportedOperationException("Local cache does not support decrement operation");
    }
    
    @Override
    public long decrement(String key, long delta) {
        throw new UnsupportedOperationException("Local cache does not support decrement operation");
    }
    
    @Override
    public void hSet(String key, String field, Object value) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public void hMSet(String key, Map<String, Object> fields) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public <T> Optional<T> hGet(String key, String field, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public Map<String, Object> hGetAll(String key) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public long hDelete(String key, String... fields) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public boolean hExists(String key, String field) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public long hLen(String key) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public Set<String> hKeys(String key) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public long hIncrement(String key, String field, long delta) {
        throw new UnsupportedOperationException("Local cache does not support hash operations");
    }
    
    @Override
    public long lPush(String key, Object... values) {
        throw new UnsupportedOperationException("Local cache does not support list operations");
    }
    
    @Override
    public long rPush(String key, Object... values) {
        throw new UnsupportedOperationException("Local cache does not support list operations");
    }
    
    @Override
    public <T> Optional<T> lPop(String key, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support list operations");
    }
    
    @Override
    public <T> Optional<T> rPop(String key, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support list operations");
    }
    
    @Override
    public <T> List<T> lRange(String key, long start, long end, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support list operations");
    }
    
    @Override
    public long lLen(String key) {
        throw new UnsupportedOperationException("Local cache does not support list operations");
    }
    
    @Override
    public long sAdd(String key, Object... values) {
        throw new UnsupportedOperationException("Local cache does not support set operations");
    }
    
    @Override
    public long sRem(String key, Object... values) {
        throw new UnsupportedOperationException("Local cache does not support set operations");
    }
    
    @Override
    public boolean sIsMember(String key, Object value) {
        throw new UnsupportedOperationException("Local cache does not support set operations");
    }
    
    @Override
    public <T> Set<T> sMembers(String key, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support set operations");
    }
    
    @Override
    public long sCard(String key) {
        throw new UnsupportedOperationException("Local cache does not support set operations");
    }
    
    @Override
    public boolean zAdd(String key, Object value, double score) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public long zAdd(String key, Map<Object, Double> values) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public <T> List<T> zRange(String key, long start, long end, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public <T> List<T> zRangeByScore(String key, double minScore, double maxScore, Class<T> type) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public Long zRank(String key, Object value) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public Double zScore(String key, Object value) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public long zCard(String key) {
        throw new UnsupportedOperationException("Local cache does not support sorted set operations");
    }
    
    @Override
    public Set<String> keys(String pattern) {
        // 简单的模式匹配实现
        Set<String> result = new HashSet<>();
        for (String key : cache.keySet()) {
            if (matchesPattern(key, pattern)) {
                result.add(key);
            }
        }
        return result;
    }
    
    @Override
    public Set<String> scan(String pattern, long count) {
        // 简化实现，忽略count参数
        return keys(pattern);
    }
    
    // ========== 异步操作 ==========
    
    @Override
    public CompletableFuture<Void> setAsync(String key, Object value) {
        return CompletableFuture.runAsync(() -> set(key, value));
    }
    
    @Override
    public <T> CompletableFuture<Optional<T>> getAsync(String key, Class<T> type) {
        return CompletableFuture.supplyAsync(() -> get(key, type));
    }
    
    @Override
    public CompletableFuture<Boolean> deleteAsync(String key) {
        return CompletableFuture.supplyAsync(() -> delete(key));
    }
    
    // ========== 管理操作 ==========
    
    @Override
    public void clear() {
        mutations.lock();
        try {
            cache.clear();
            if (recency != null) {
                recency.clear();
            }
            fifo.clear();
            frequencies.clear();
            hitCount.reset();
            missCount.reset();
            evictionCount.reset();
        } finally {
            mutations.unlock();
        }
        log.info("Local cache cleared");
    }

    @Override
    public CacheStats getStats() {
        return new LocalCacheStats();
    }
    
    @Override
    public String getName() {
        return "LocalCache";
    }
    
    @Override
    public boolean isAvailable() {
        return true; // 本地缓存总是可用的
    }
    
    /**
     * 清理过期条目
     */
    private void cleanupExpired() {
        try {
            for (CacheEntry entry : cache.values()) {
                if (entry.isExpired()) {
                    removeExpired(entry);
                }
            }
        } catch (Exception e) {
            log.error("Error during local cache cleanup", e);
        }
    }

    private void removeExpired(CacheEntry entry) {
        mutations.lock();
        try {
            // 扫描后可能有人覆盖了同一键，或者延长了原值的有效期。
            if (entry.isExpired() && cache.remove(entry.key, entry)) {
                unindex(entry);
            }
        } finally {
            mutations.unlock();
        }
    }

    private void recordHit(CacheEntry entry, long sequence) {
        if (config.getEvictionPolicy() == EvictionPolicy.LRU) {
            recency.touch(entry, sequence);
        } else if (config.getEvictionPolicy() == EvictionPolicy.LFU) {
            mutations.lock();
            try {
                if (cache.get(entry.key) == entry) {
                    unindex(entry);
                    entry.frequency++;
                    index(entry);
                }
            } finally {
                mutations.unlock();
            }
        }
    }

    private void index(CacheEntry entry) {
        switch (config.getEvictionPolicy()) {
            case LRU -> recency.add(entry);
            case FIFO -> fifo.add(entry);
            case LFU -> frequencies.computeIfAbsent(entry.frequency, count -> new LinkedHashSet<>()).add(entry);
        }
    }

    private void unindex(CacheEntry entry) {
        switch (config.getEvictionPolicy()) {
            case LRU -> recency.remove(entry);
            case FIFO -> fifo.remove(entry);
            case LFU -> {
                LinkedHashSet<CacheEntry> group = frequencies.get(entry.frequency);
                group.remove(entry);
                if (group.isEmpty()) {
                    frequencies.remove(entry.frequency);
                }
            }
        }
    }

    private void evictOne() {
        CacheEntry entry = switch (config.getEvictionPolicy()) {
            case LRU -> recency.removeFirst();
            case FIFO -> fifo.removeFirst();
            case LFU -> {
                CacheEntry victim = frequencies.firstEntry().getValue().getFirst();
                unindex(victim);
                yield victim;
            }
        };
        cache.remove(entry.key, entry);
        evictionCount.increment();
    }

    /**
     * 按组维护最早访问顺序。命中只会让访问序号增加，索引里的最小值始终是下界。
     * 只要第一组的候选序号仍有效，它就是全局最久未使用的条目。
     * 写入时仅复核排在最前且已被访问的组，组内换位和索引增删由 mutations 保护。
     */
    private static final class LruIndex {
        private static final AtomicLongFieldUpdater<CacheEntry> ACCESS =
                AtomicLongFieldUpdater.newUpdater(CacheEntry.class, "lastAccess");
        private final AccessClock clock = new AccessClock();
        private final TreeSet<LruGroup> ordered = new TreeSet<>(
                Comparator.comparingLong((LruGroup group) -> group.earliest).thenComparingInt(group -> group.id));
        private final ArrayDeque<LruGroup> available = new ArrayDeque<>();
        private int nextId;

        void touch(CacheEntry entry, long sequence) {
            ACCESS.accumulateAndGet(entry, sequence, Math::max);
            clock.publish(sequence);
        }

        void add(CacheEntry entry) {
            if (available.isEmpty()) {
                available.addLast(new LruGroup(nextId++));
            }
            LruGroup group = available.getFirst();
            entry.lastAccess = clock.next();
            entry.group = group;
            entry.offset = group.size;
            group.entries[group.size++] = entry;
            if (group.size == 1) {
                group.oldest = entry;
                group.earliest = entry.lastAccess;
                ordered.add(group);
            }
            if (group.size == group.entries.length) {
                available.removeFirst();
            }
        }

        void remove(CacheEntry entry) {
            LruGroup group = entry.group;
            if (group.size == group.entries.length) {
                available.addLast(group);
            }
            CacheEntry tail = group.entries[--group.size];
            group.entries[entry.offset] = tail;
            tail.offset = entry.offset;
            group.entries[group.size] = null;
            if (entry == group.oldest) {
                refresh(group);
            }
        }

        CacheEntry removeFirst() {
            while (true) {
                LruGroup group = ordered.first();
                CacheEntry victim = group.oldest;
                if (victim.lastAccess == group.earliest) {
                    remove(victim);
                    return victim;
                }
                refresh(group);
            }
        }

        private void refresh(LruGroup group) {
            ordered.remove(group);
            if (group.size == 0) {
                group.oldest = null;
                return;
            }
            CacheEntry first = group.entries[0];
            long earliest = first.lastAccess;
            for (int i = 1; i < group.size; i++) {
                CacheEntry candidate = group.entries[i];
                long sequence = candidate.lastAccess;
                if (sequence < earliest) {
                    earliest = sequence;
                    first = candidate;
                }
            }
            group.earliest = earliest;
            group.oldest = first;
            ordered.add(group);
        }

        void clear() {
            ordered.clear();
            available.clear();
            nextId = 0;
        }
    }

    private static final class LruGroup {
        final int id;
        final CacheEntry[] entries = new CacheEntry[64];
        int size;
        long earliest;
        CacheEntry oldest;

        LruGroup(int id) {
            this.id = id;
        }
    }

    /**
     * 同一时钟刻度内也要区分先后。计数器分散写入，避免多核命中争用同一缓存行。
     * 调用结束前至少有一个计数器达到本次序号。下一次访问取最大值加一，并发同号按组号和组内位置定序。
     */
    private static final class AccessClock {
        private static final int LANES = 8;
        private static final int STRIDE = 16;
        private final AtomicLongArray counters = new AtomicLongArray(LANES * STRIDE);

        long candidate() {
            long latest = 0;
            for (int i = 0; i < counters.length(); i += STRIDE) {
                latest = Math.max(latest, counters.get(i));
            }
            return latest + 1;
        }

        long next() {
            long sequence = candidate();
            publish(sequence);
            return sequence;
        }

        void publish(long sequence) {
            // 其他并发调用已推进时钟时，不再争写计数器。
            for (int i = 0; i < counters.length(); i += STRIDE) {
                if (counters.get(i) >= sequence) {
                    return;
                }
            }
            int lane = (int) (Thread.currentThread().threadId() & (LANES - 1)) * STRIDE;
            counters.accumulateAndGet(lane, sequence, Math::max);
        }
    }

    /**
     * 简单的模式匹配
     */
    private boolean matchesPattern(String key, String pattern) {
        if (pattern == null || "*".equals(pattern)) {
            return true;
        }
        
        // 简化实现，只支持*通配符
        return key.matches(pattern.replace("*", ".*"));
    }
    
    /**
     * 销毁缓存管理器
     */
    public void destroy() {
        if (cleanupExecutor != null && !cleanupExecutor.isShutdown()) {
            cleanupExecutor.shutdown();
            try {
                if (!cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    cleanupExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                cleanupExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        
        clear();
        log.info("LocalCacheManager destroyed");
    }
    
    /**
     * 本地缓存统计信息
     */
    private class LocalCacheStats implements CacheStats {
        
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
            return total == 0 ? 0.0 : (double) h / total;
        }
        
        @Override
        public long getSize() {
            return cache.size();
        }
        
        @Override
        public long getEvictionCount() {
            return evictionCount.sum();
        }
    }
    
    /**
     * 缓存条目
     */
    private static final class CacheEntry {
        private final String key;
        private final Object value;
        private volatile Instant expireTime;
        private long frequency;
        private volatile long lastAccess;
        private LruGroup group;
        private int offset;

        private CacheEntry(String key, Object value, Duration duration) {
            this.key = key;
            this.value = value;
            this.expireTime = duration == null ? null : Instant.now().plus(duration);
        }

        private boolean isExpired() {
            Instant deadline = expireTime;
            return deadline != null && Instant.now().isAfter(deadline);
        }
    }

    /**
     * 本地缓存配置
     */
    public static class LocalCacheConfig {
        private final int maxSize;
        private final int initialCapacity;
        private final Duration defaultTtl;
        private final Duration cleanupInterval;
        private final EvictionPolicy evictionPolicy;
        
        public LocalCacheConfig(int maxSize, int initialCapacity, Duration defaultTtl, 
                               Duration cleanupInterval, EvictionPolicy evictionPolicy) {
            this.maxSize = maxSize;
            this.initialCapacity = initialCapacity;
            this.defaultTtl = defaultTtl;
            this.cleanupInterval = cleanupInterval;
            this.evictionPolicy = evictionPolicy;
        }
        
        public static LocalCacheConfig defaultConfig() {
            return new LocalCacheConfig(
                    10000,                          // maxSize
                    1000,                           // initialCapacity
                    Duration.ofMinutes(10),         // defaultTtl
                    Duration.ofMinutes(5),          // cleanupInterval
                    EvictionPolicy.LRU              // evictionPolicy
            );
        }
        
        public int getMaxSize() { return maxSize; }
        public int getInitialCapacity() { return initialCapacity; }
        public Duration getDefaultTtl() { return defaultTtl; }
        public Duration getCleanupInterval() { return cleanupInterval; }
        public EvictionPolicy getEvictionPolicy() { return evictionPolicy; }
    }
    
    /**
     * LocalCacheManager构建器
     */
    public static class Builder {
        private int maximumSize = 10000;
        private int initialCapacity = 1000;
        private Duration expireAfterWrite = Duration.ofMinutes(30);
        private Duration expireAfterAccess = Duration.ofHours(1);
        private Duration cleanupInterval = Duration.ofMinutes(5);
        private EvictionPolicy evictionPolicy = EvictionPolicy.LRU;
        private boolean recordStats = true;
        
        public Builder maximumSize(int maximumSize) {
            this.maximumSize = maximumSize;
            return this;
        }
        
        public Builder initialCapacity(int initialCapacity) {
            this.initialCapacity = initialCapacity;
            return this;
        }
        
        public Builder expireAfterWrite(Duration expireAfterWrite) {
            this.expireAfterWrite = expireAfterWrite;
            return this;
        }
        
        public Builder expireAfterAccess(Duration expireAfterAccess) {
            this.expireAfterAccess = expireAfterAccess;
            return this;
        }
        
        public Builder cleanupInterval(Duration cleanupInterval) {
            this.cleanupInterval = cleanupInterval;
            return this;
        }
        
        public Builder evictionPolicy(EvictionPolicy evictionPolicy) {
            this.evictionPolicy = evictionPolicy;
            return this;
        }
        
        public Builder recordStats(boolean recordStats) {
            this.recordStats = recordStats;
            return this;
        }
        
        public LocalCacheManager build() {
            LocalCacheConfig config = new LocalCacheConfig(
                    maximumSize,
                    initialCapacity,
                    expireAfterWrite,
                    cleanupInterval,
                    evictionPolicy
            );
            return new LocalCacheManager(config);
        }
    }
    
    /**
     * 创建构建器
     */
    public static Builder builder() {
        return new Builder();
    }
    
    /**
     * 驱逐策略
     */
    public enum EvictionPolicy {
        LRU, LFU, FIFO
    }
}
