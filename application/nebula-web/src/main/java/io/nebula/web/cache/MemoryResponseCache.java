package io.nebula.web.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 按写入顺序淘汰。所有条目、顺序及大小的读写都由同一把锁保护。 */
public class MemoryResponseCache implements ResponseCache {

    private static final Logger logger = LoggerFactory.getLogger(MemoryResponseCache.class);
    private final LinkedHashMap<String, CacheEntry> cache = new LinkedHashMap<>();
    private final int maxSize;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "nebula-response-cache-cleaner");
        thread.setDaemon(true);
        return thread;
    });

    public MemoryResponseCache(int maxSize) {
        this(maxSize, System::currentTimeMillis);
    }

    MemoryResponseCache(int maxSize, LongSupplier clock) {
        if (maxSize < 0) {
            throw new IllegalArgumentException("响应缓存条数上限不能为负数");
        }
        this.maxSize = maxSize;
        this.clock = clock;
        if (maxSize > 0) {
            scheduler.scheduleAtFixedRate(this::cleanupExpired, 1, 1, TimeUnit.MINUTES);
        }
    }

    @Override
    public CachedResponse get(String key) {
        synchronized (cache) {
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                return null;
            }
            if (entry.expired(clock.getAsLong())) {
                cache.remove(key);
                return null;
            }
            return entry.response();
        }
    }

    @Override
    public void put(String key, CachedResponse response, int ttlSeconds) {
        if (maxSize == 0 || response == null || ttlSeconds <= 0) {
            return;
        }
        long expiry = clock.getAsLong() + ttlSeconds * 1000L;
        synchronized (cache) {
            if (cache.size() == maxSize && !cache.containsKey(key)) {
                cache.pollFirstEntry();
            }
            cache.putLast(key, new CacheEntry(response, expiry));
        }
    }

    @Override
    public void remove(String key) {
        synchronized (cache) {
            cache.remove(key);
        }
    }

    @Override
    public void clear() {
        synchronized (cache) {
            cache.clear();
        }
    }

    @Override
    public boolean exists(String key) {
        return get(key) != null;
    }

    @Override
    public int size() {
        synchronized (cache) {
            return cache.size();
        }
    }

    void cleanupExpired() {
        synchronized (cache) {
            long now = clock.getAsLong();
            cache.values().removeIf(entry -> entry.expired(now));
        }
    }

    public CacheStats getStats() {
        int size = size();
        return new CacheStats(size, maxSize, size);
    }

    public void shutdown() {
        scheduler.shutdown();
        clear();
        logger.info("Memory response cache shutdown");
    }

    private record CacheEntry(CachedResponse response, long expiryTime) {
        boolean expired(long now) {
            return now >= expiryTime;
        }
    }

    /** 缓存统计信息 */
    public static class CacheStats {
        private final int currentSize;
        private final int maxSize;
        private final int actualEntries;
        
        public CacheStats(int currentSize, int maxSize, int actualEntries) {
            this.currentSize = currentSize;
            this.maxSize = maxSize;
            this.actualEntries = actualEntries;
        }
        
        public int getCurrentSize() {
            return currentSize;
        }
        
        public int getMaxSize() {
            return maxSize;
        }
        
        public int getActualEntries() {
            return actualEntries;
        }
        
        public double getUsageRatio() {
            return maxSize > 0 ? (double) currentSize / maxSize : 0.0;
        }
        
        @Override
        public String toString() {
            return String.format("CacheStats{size=%d/%d (%.1f%%), entries=%d}", 
                currentSize, maxSize, getUsageRatio() * 100, actualEntries);
        }
    }
}
