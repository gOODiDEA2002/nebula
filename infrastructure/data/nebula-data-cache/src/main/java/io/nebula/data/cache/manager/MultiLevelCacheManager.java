package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.RedisCacheMethods;
import io.nebula.data.cache.sync.CacheInvalidationBroadcaster;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.Assert;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ForkJoinPool;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * 多级缓存管理器
 * 支持L1本地缓存 + L2远程缓存的多级缓存架构
 *
 * <p>CD-10 可靠性增强:</p>
 * <ul>
 *   <li>跨节点失效: 注入 {@link CacheInvalidationBroadcaster} 后, set/delete/clear 等写操作
 *       会广播失效通知, 其他节点驱逐各自 L1 的过期副本(否则旧值会残留到 L1 TTL 自然到期)</li>
 *   <li>击穿防护: {@code getOrSet} 按 key single-flight, 并发同 key miss 只有一个线程回源,
 *       其余线程等待其结果</li>
 *   <li>穿透防护: 可配置空值哨兵({@code nullCachingEnabled}), 回源 null 时写入短 TTL 哨兵,
 *       窗口期内不再重复回源不存在的 key。普通读取将哨兵视为未命中，启用期间禁止业务显式写入保留值</li>
 * </ul>
 * 
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
public class MultiLevelCacheManager implements CacheManager {
    
    /**
     * 空值哨兵: 以普通字符串值存入 L1/L2(可跨节点、可序列化), getOrSet 读到时返回 null 且不回源
     */
    static final String NULL_SENTINEL = "__NEBULA_NULL__";
    
    private final CacheManager l1Cache;    // 本地缓存（L1）
    private final CacheManager l2Cache;    // 远程缓存（L2）
    private final MultiLevelCacheConfig config;
    private final RedisCacheMethods methods;
    private final CacheProxyPolicy proxy;
    private final boolean customRead;
    private final boolean asyncTtl;
    private final boolean publishAsync;

    private final CacheWriteOrder<Load> writes = new CacheWriteOrder<>();
    // 按进入顺序保存本线程拥有的加载，末项是发起下一次嵌套调用的父加载。
    private final ThreadLocal<LinkedHashMap<String, Load>> loading = new ThreadLocal<>();
    private final Object dependencies = new Object();

    private static final class RecursiveLoadException extends IllegalStateException {
        RecursiveLoadException(String key) {
            super("递归加载缓存键: " + key);
        }
    }

    private record Handoff(Load candidate, RuntimeException failure) {}

    private static final class Load {
        private final Class<?> type;

        private Load(Class<?> type) {
            this.type = type;
        }

        // 同步嵌套调用只会同时依赖一个子加载。该字段只在 dependencies 锁下访问。
        private Load child;
        private boolean publishing;
        private final CompletableFuture<Object> result = new CompletableFuture<>();
        // 在 writes 锁内优先选同类型候补。所有类型共用一次接手机会。
        private Load standby;
        private final CompletableFuture<Handoff> handoff = new CompletableFuture<>();

        private void register(Load candidate) {
            if (!handoff.isDone() && (standby == null || standby.type != type && candidate.type == type)) {
                standby = candidate;
            }
        }

        private Handoff awaitHandoff() {
            return handoff.join();
        }

        private Object awaitResult() {
            try {
                return result.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException failure) {
                    throw failure;
                }
                if (e.getCause() instanceof Error error) {
                    throw error;
                }
                throw e;
            }
        }
    }

    /**
     * 跨节点失效广播器(可选, 由自动配置在 multi-level + Redis 场景注入)
     */
    private volatile CacheInvalidationBroadcaster invalidationBroadcaster;
    
    // 固定数量的分组，避免为每个历史 key 永久保存版本号。锁只保护本地操作。
    private static final class Stripe {
        volatile long version;
    }

    private final Stripe[] stripes = new Stripe[128];

    private Stripe stripe(String key) {
        return stripes[Math.floorMod(Objects.hashCode(key), stripes.length)];
    }

    // 统计信息
    private volatile long l1HitCount = 0;
    private volatile long l2HitCount = 0;
    private volatile long missCount = 0;
    private volatile long totalRequestCount = 0;
    
    public MultiLevelCacheManager(CacheManager l1Cache, CacheManager l2Cache) {
        this(l1Cache, l2Cache, MultiLevelCacheConfig.defaultConfig());
    }
    
    public MultiLevelCacheManager(CacheManager l1Cache, CacheManager l2Cache, MultiLevelCacheConfig config) {
        Assert.notNull(l1Cache, "L1 cache cannot be null");
        Assert.notNull(l2Cache, "L2 cache cannot be null");
        Assert.notNull(config, "Config cannot be null");
        
        this.l1Cache = l1Cache;
        this.l2Cache = l2Cache;
        this.config = config;
        this.proxy = CacheProxyPolicy.inspect(l2Cache);
        this.methods = proxy == null && l2Cache instanceof DefaultCacheManager redis ? RedisCacheMethods.of(redis) : null;
        this.customRead = methods != null ? methods.customRead() : proxy != null || !CacheProxyPolicy.builtinRead(l2Cache);
        this.asyncTtl = proxy != null ? proxy.asyncTtl()
                : methods != null ? methods.asyncTtl() : l2Cache instanceof AsyncTtlCache;
        this.publishAsync = methods != null ? methods.publishAsync() : proxy == null && asyncTtl;
        Arrays.setAll(stripes, i -> new Stripe());
        
        log.info("MultiLevelCacheManager initialized with L1: {}, L2: {}", 
                l1Cache.getName(), l2Cache.getName());
    }
    
    @Override
    public void set(String key, Object value) {
        if (config.isL2WriteEnabled() && plainOnly()) {
            checkBusinessValue(value);
            store(key, value, config.getDefaultTtl());
        } else {
            set(key, value, config.getDefaultTtl());
        }
    }
    
    @Override
    public void set(String key, Object value, Duration duration) {
        checkBusinessValue(value);
        if (duration != null && config.isL2WriteEnabled() && plainOnly()) {
            throw new UnsupportedOperationException("旧缓存扩展不支持指定写入期限");
        }
        store(key, value, duration);
    }

    private boolean plainOnly() {
        return proxy != null ? proxy.plainWrite() : methods != null && methods.plainOnly();
    }

    private void checkBusinessValue(Object value) {
        if (isNullMarker(value)) {
            throw new IllegalArgumentException("启用空值缓存时不能显式写入保留的空值标记");
        }
    }

    private boolean isNullMarker(Object value) {
        return config.isNullCachingEnabled() && NULL_SENTINEL.equals(value);
    }

    private void store(String key, Object value, Duration duration) {
        long version = stripe(key).version;
        var active = loading.get();
        Load owner = active == null ? null : active.get(key);
        Load publication = owner != null && owner.publishing ? owner : null;
        try (var turn = writes.reserveSet(key, publication)) {
            if (turn == null) {
                return;
            }
            turn.await();
            long start = System.nanoTime();
            if (config.isL2WriteEnabled()) {
                try {
                    if (proxy != null) {
                        writeProxy(key, value, duration);
                        invalidateCopies(key);
                        return;
                    }
                    if (l2Cache instanceof DefaultCacheManager redis) {
                        if (methods.plainOnly() && publication == null) {
                            redis.set(key, value);
                            invalidateCopies(key);
                            return;
                        }
                        if (publication != null && methods.conditionalFill()) {
                            if (!redis.fillIfAbsent(key, value, duration)) {
                                evictCopy(key);
                                return;
                            }
                            // 扩展可能转换内容或缩短期限，不能把回源原值直接发布到一级。
                            if (!methods.nativeFill()) {
                                invalidateCopies(key);
                                return;
                            }
                        } else if (!methods.confirmedWrite()) {
                            redis.set(key, value, duration);
                            invalidateCopies(key);
                            return;
                        } else {
                            redis.setConfirmed(key, value, duration);
                        }
                    } else {
                        l2Cache.set(key, value, duration);
                    }
                } catch (RuntimeException failure) {
                    invalidateCopies(key);
                    // 回源已经完成，缓存写入失败不应重试业务查询或丢弃本次查询结果。
                    if (publication != null) {
                        log.warn("回源结果未写入缓存: key={}", key, failure);
                        return;
                    }
                    throw failure;
                }
            }
            try {
                storeLocal(key, value, duration, version, start);
            } finally {
                broadcastEvict(key);
            }
            log.debug("Set cache key: {} with duration: {}", key, duration);
        } catch (Exception e) {
            log.error("Error setting cache key: {}", key, e);
            throw new RuntimeException("Failed to set cache", e);
        }
    }
    
    private void writeProxy(String key, Object value, Duration duration) {
        if (proxy.plainWrite() || duration == null) {
            l2Cache.set(key, value);
        } else {
            l2Cache.set(key, value, duration);
        }
    }

    @Override
    public <T> Optional<T> get(String key, Class<T> type) {
        if (!config.isNullCachingEnabled()) {
            return read(key, type, false);
        }
        Object value = lookupRaw(key, type, false);
        return value == NULL_HIT ? Optional.empty() : Optional.ofNullable(type.cast(value));
    }

    private <T> Optional<T> read(String key, Class<T> type, boolean recovering) {
        totalRequestCount++;
        
        try {
            // 先从L1缓存获取
            if (config.isL1ReadEnabled() && !requiresCustomRead()) {
                Optional<T> l1Result = l1Cache.get(key, type);
                if (l1Result.isPresent()) {
                    l1HitCount++;
                    log.debug("L1 cache hit for key: {}", key);
                    return l1Result;
                }
            }
            
            // L1未命中，从L2缓存获取
            if (config.isL2ReadEnabled()) {
                Optional<T> result = readRemote(key, type, recovering);
                if (result.isPresent()) {
                    l2HitCount++;
                    return result;
                }
            }

            // 都未命中
            missCount++;
            log.debug("Cache miss for key: {}", key);
            return Optional.empty();
            
        } catch (Exception e) {
            // 首次读取沿用缓存不可用时回源的规则。补救时必须先确认缓存确实未命中。
            if (recovering) {
                throw e;
            }
            log.error("Error getting cache key: {}", key, e);
            return Optional.empty();
        }
    }
    
    private boolean requiresCustomRead() {
        return config.isL2ReadEnabled() && customRead;
    }

    private <T> Optional<T> readRemote(String key, Class<T> type, boolean recovering) {
        boolean writeBack = methods != null && config.isL1ReadEnabled() && config.isL1WriteBackEnabled()
                && methods.snapshot();
        if (methods == null || !(l2Cache instanceof DefaultCacheManager redis)
                || (recovering ? !methods.strictSnapshot() : !writeBack)) {
            return l2Cache.get(key, type);
        }
        Stripe stripe = stripe(key);
        long version = stripe.version;
        long start = System.nanoTime();
        var snapshot = recovering ? redis.getWithTtlConfirmed(key, type) : redis.getWithTtl(key, type);
        if (writeBack && !methods.customRead() && snapshot.value().isPresent() && (snapshot.ttlMillis() > 0 || snapshot.ttlMillis() == -1)) {
            synchronized (stripe) {
                if (version == stripe.version) {
                    Duration ttl = config.getL1WriteBackTtl();
                    if (snapshot.ttlMillis() > 0) {
                        ttl = limitDuration(ttl, snapshot.ttlMillis(), start);
                    }
                    if (ttl.isPositive()) {
                        try {
                            l1Cache.set(key, snapshot.value().get(), ttl);
                        } catch (Exception e) {
                            log.warn("回填本地缓存失败: key={}", key, e);
                        }
                    }
                }
            }
        }
        return snapshot.value();
    }

    private Duration limitDuration(Duration limit, long ttlMillis, long start) {
        // 按毫秒向上取整扣除读取、反序列化和等待锁的时间。
        long remaining = ttlMillis - (System.nanoTime() - start + 999_999) / 1_000_000;
        return Duration.ofMillis(Math.min(limit.toMillis(), remaining));
    }

    private void storeLocal(String key, Object value, Duration duration, long version, long start) {
        if (requiresCustomRead()) {
            evictCopy(key);
            return;
        }
        updateLocal(key, version, () -> {
            Duration ttl = getL1Duration(duration);
            if (config.isL2WriteEnabled() && duration != null) {
                ttl = limitDuration(ttl, duration.toMillis(), start);
            }
            if (ttl.isPositive()) {
                l1Cache.set(key, value, ttl);
            } else {
                l1Cache.delete(key);
            }
        });
    }

    private void updateLocal(String key, long version, Runnable write) {
        Stripe stripe = stripe(key);
        synchronized (stripe) {
            boolean unchanged = stripe.version == version;
            stripe.version++;
            if (config.isL1WriteEnabled() && (unchanged || !config.isL2WriteEnabled())) {
                write.run();
            } else if (canHaveLocalCopy()) {
                // 只读副本和并发覆盖后的副本都需要从 L2 重读。
                try {
                    l1Cache.delete(key);
                } catch (RuntimeException failure) {
                    log.error("驱逐本地缓存失败: key={}", key, failure);
                }
            }
        }
    }

    private boolean canHaveLocalCopy() {
        return config.isL1ReadEnabled() || config.isL1WriteEnabled() || config.isL1WriteBackEnabled();
    }

    private boolean evictLocal(String key) {
        Stripe stripe = stripe(key);
        synchronized (stripe) {
            stripe.version++;
            return canHaveLocalCopy() && l1Cache.delete(key);
        }
    }

    private void clearLocal() {
        for (Stripe stripe : stripes) {
            synchronized (stripe) {
                stripe.version++;
            }
        }
        if (canHaveLocalCopy()) {
            l1Cache.clear();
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
    
    /**
     * 命中空值哨兵时 lookupRaw 的内部返回标记(引用比较, 区别于"未命中"的 null)
     */
    private static final Object NULL_HIT = new Object();
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> T getOrSet(String key, Class<T> type, Supplier<T> supplier, Duration duration) {
        Object cached = lookupRaw(key, type, false);
        if (cached == NULL_HIT) {
            return null;
        }
        if (cached != null) {
            return (T) cached;
        }
        
        var active = loading.get();
        if (active != null && active.containsKey(key)) {
            throw new RecursiveLoadException(key);
        }
        Load mine = new Load(type);
        Load parent = active == null ? null : active.lastEntry().getValue();
        while (true) {
            Load current = writes.joinLoad(key, mine, existing -> {
                link(parent, existing, key);
                existing.register(mine);
            });
            try {
                if (current == null) {
                    link(parent, mine, key);
                    return load(key, type, supplier, duration, mine, null);
                }
                Handoff retry = current.awaitHandoff();
                if (retry != null && retry.candidate() == mine) {
                    return load(key, type, supplier, duration, current, retry.failure());
                }
                if ((retry == null ? current.type : retry.candidate().type) == type) {
                    return (T) current.awaitResult();
                }
                if (retry == null) {
                    // 首次成功后允许其他类型开启独立加载。取消、递归等不可补救错误直接传播。
                    current.awaitResult();
                    writes.leaveLoad(key, current);
                    continue;
                }
                // 补救结束后只按自身类型复查，既不消费其他类型的结果，也不开启第三次查询。
                current.result.handle((value, error) -> null).join();
                Object checked = lookupRaw(key, type, true);
                if (checked != null) return checked == NULL_HIT ? null : type.cast(checked);
                current.awaitResult();
                throw retry.failure();
            } finally {
                unlink(parent);
            }
        }
    }

    private void link(Load parent, Load target, String key) {
        if (parent == null) return;
        // 新建子加载也要登记，否则 A 同步加载 B，B 等 C，C 等 A 时会漏判。
        synchronized (dependencies) {
            for (Load node = target; node != null && !node.result.isDone(); node = node.child) {
                if (node == parent) {
                    throw new RecursiveLoadException(key);
                }
            }
            parent.child = target;
        }
    }

    private void unlink(Load parent) {
        if (parent != null) {
            synchronized (dependencies) {
                parent.child = null;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T load(String key, Class<T> type, Supplier<T> supplier, Duration duration,
                       Load load, RuntimeException firstFailure) {
        boolean callingSupplier = false;
        try {
            if (firstFailure != null && Thread.currentThread().isInterrupted()) {
                throw firstFailure;
            }
            Object cached;
            try {
                cached = lookupRaw(key, type, firstFailure != null);
            } catch (RuntimeException failure) {
                if (firstFailure != null && firstFailure != failure) {
                    failure.addSuppressed(firstFailure);
                }
                throw failure;
            }
            T value;
            if (cached == null) {
                var active = loading.get();
                if (active == null) {
                    active = new LinkedHashMap<>();
                    loading.set(active);
                }
                active.put(key, load);
                try {
                    callingSupplier = true;
                    value = supplier.get();
                    callingSupplier = false;
                    load.publishing = true;
                    cacheLoadedValue(key, value, duration);
                } finally {
                    active.remove(key);
                    if (active.isEmpty()) {
                        loading.remove();
                    }
                }
            } else {
                value = cached == NULL_HIT ? null : (T) cached;
            }
            load.result.complete(value);
            return value;
        } catch (Throwable failure) {
            Load candidate;
            synchronized (writes) {
                candidate = load.standby;
            }
            if (firstFailure == null && callingSupplier && candidate != null
                    && failure instanceof RuntimeException e && canRecover(e)) {
                // 原调用方即将失败返回，先解除它的依赖，避免接手者反向调用时误判。
                var active = loading.get();
                if (active != null) {
                    unlink(active.lastEntry().getValue());
                }
                load.handoff.complete(new Handoff(candidate, e));
            } else {
                load.result.completeExceptionally(failure);
            }
            throw failure;
        } finally {
            // 接手时由等待线程负责完成这一轮，旧调用不能移除下一轮的登记。
            load.handoff.complete(null);
            if (load.result.isDone()) {
                writes.leaveLoad(key, load);
            }
        }
    }

    private static boolean canRecover(RuntimeException failure) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (!visited.add(cause) || cause instanceof CancellationException
                    || cause instanceof RecursiveLoadException || cause instanceof InterruptedException || cause instanceof Error) {
                return false;
            }
        }
        return true;
    }

    /**
     * 缓存查找: 未命中返回 null; 命中空值哨兵返回 {@link #NULL_HIT}; 否则返回命中的值
     */
    private Object lookupRaw(String key, Class<?> type, boolean recovering) {
        if (requiresCustomRead()) {
            Object value = read(key, type, recovering).orElse(null);
            if (isNullMarker(value)) return NULL_HIT;
            boolean unconfirmed = recovering && (methods == null || !methods.strictSnapshot());
            if (value == null && config.isNullCachingEnabled() && type != Object.class && (!recovering || unconfirmed)) {
                // 宽类型仅用于辨认保留标记，不能把被业务类型过滤的值交还调用方。
                try {
                    if (l2Cache.get(key, Object.class).filter(this::isNullMarker).isPresent()) return NULL_HIT;
                } catch (RuntimeException failure) {
                    if (recovering) throw failure;
                    log.debug("无法确认空值标记: key={}", key, failure);
                }
            }
            if (unconfirmed && value == null) {
                throw new IllegalStateException("自定义读取无法确认缓存未命中");
            }
            return value;
        }
        // 先以 Object 读取: 同时识别空值哨兵与正常值, 避免以业务类型读哨兵触发类型不匹配告警
        Optional<Object> raw = read(key, Object.class, recovering);
        if (raw.isEmpty()) {
            return null;
        }
        Object value = raw.get();
        if (isNullMarker(value)) {
            log.debug("Null sentinel hit for key: {}, skip loading", key);
            return NULL_HIT;
        }
        if (type.isInstance(value)) {
            return value;
        }
        // 反序列化产物与目标类型不一致(如 L2 JSON 反序列化出 Map): 走类型感知的 get 让实现层转换
        Object converted = read(key, type, recovering).orElse(null);
        if (recovering && converted == null) {
            throw new IllegalStateException("复查命中的缓存值无法转换为目标类型");
        }
        return isNullMarker(converted) ? NULL_HIT : converted;
    }
    
    /**
     * 写入加载结果: 非空值正常写入; null 且启用穿透防护时写短 TTL 空值哨兵
     */
    private void cacheLoadedValue(String key, Object value, Duration duration) {
        if (config.isL2WriteEnabled() && methods == null && customRead) {
            // 过滤后返回空值不证明键不存在，不能用普通写入覆盖被过滤的数据。
            return;
        }
        if (config.isL2WriteEnabled() && methods != null) {
            // 扩展只接收业务值，不能把内部空值标记交给自定义转换。
            if (methods.conditionalFill() && !methods.nativeFill()) {
                if (value != null && !isNullMarker(value)) store(key, value, duration);
                return;
            }
            if (methods.plainOnly()) return;
        }
        if (value != null) {
            if (!isNullMarker(value)) {
                set(key, value, duration);
            }
        } else if (config.isNullCachingEnabled()) {
            store(key, NULL_SENTINEL, config.getNullValueTtl());
            log.debug("Cached null sentinel for key: {} with TTL: {}", key, config.getNullValueTtl());
        }
    }
    
    @Override
    public boolean delete(String key) {
        try (var turn = writes.reserveMutation(key)) {
            turn.await();
            if (config.isL2WriteEnabled()) {
                try {
                    return l2Cache.delete(key);
                } finally {
                    invalidateCopies(key);
                }
            }
            try {
                return evictLocal(key);
            } finally {
                broadcastEvict(key);
            }
        } catch (Exception e) {
            log.error("Error deleting cache key: {}", key, e);
            return false;
        }
    }
    
    @Override
    public long delete(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        
        long count = 0;
        for (String key : new LinkedHashSet<>(keys)) {
            if (delete(key)) {
                count++;
            }
        }
        return count;
    }
    
    @Override
    public boolean exists(String key) {
        try {
            // 检查L1缓存
            if (config.isL1ReadEnabled() && l1Cache.exists(key)) {
                return true;
            }
            
            // 检查L2缓存
            if (config.isL2ReadEnabled() && l2Cache.exists(key)) {
                return true;
            }
            
            return false;
        } catch (Exception e) {
            log.error("Error checking existence of cache key: {}", key, e);
            return false;
        }
    }
    
    @Override
    public boolean expire(String key, Duration duration) {
        try (var turn = writes.reserveMutation(key)) {
            turn.await();
            if (config.isL2WriteEnabled()) {
                try {
                    return l2Cache.expire(key, duration);
                } finally {
                    invalidateCopies(key);
                }
            }
            Stripe stripe = stripe(key);
            synchronized (stripe) {
                stripe.version++;
                Duration ttl = getL1Duration(duration);
                if (config.isL1WriteEnabled() && ttl.isPositive()) {
                    return l1Cache.expire(key, ttl);
                }
                if (canHaveLocalCopy()) {
                    l1Cache.delete(key);
                }
                return false;
            }
        } catch (Exception e) {
            log.error("Error setting expiration for cache key: {}", key, e);
            return false;
        }
    }
    
    @Override
    public Duration getExpire(String key) {
        try {
            // 优先从L2获取过期时间（更准确）
            if (config.isL2ReadEnabled()) {
                Duration l2Expire = l2Cache.getExpire(key);
                if (!l2Expire.equals(Duration.ofSeconds(-1))) {
                    return l2Expire;
                }
            }
            
            // 从L1获取
            if (config.isL1ReadEnabled()) {
                return l1Cache.getExpire(key);
            }
            
            return Duration.ofSeconds(-1);
        } catch (Exception e) {
            log.error("Error getting expiration for cache key: {}", key, e);
            return Duration.ofSeconds(-1);
        }
    }
    
    @Override
    public boolean persist(String key) {
        try (var turn = writes.reserveMutation(key)) {
            turn.await();
            if (!config.isL2WriteEnabled()) {
                if (!config.isL1WriteEnabled()) {
                    evictCopy(key);
                    return false;
                }
                Stripe stripe = stripe(key);
                synchronized (stripe) {
                    stripe.version++;
                    return l1Cache.persist(key);
                }
            }
            try {
                return l2Cache.persist(key);
            } finally {
                invalidateCopies(key);
            }
        } catch (Exception e) {
            log.error("Error persisting cache key: {}", key, e);
            return false;
        }
    }

    // 远端键可能已被替换或删除。两项清理分别执行，失败时保留远端操作结果。
    private void invalidateCopies(String key) {
        evictCopy(key);
        broadcastEvict(key);
    }

    private void evictCopy(String key) {
        try {
            evictLocal(key);
        } catch (RuntimeException e) {
            log.error("驱逐本地缓存失败: key={}", key, e);
        }
    }

    // ========== 数值操作（委托给L2缓存） ==========
    
    @Override
    public long increment(String key) {
        return changeRemote(key, () -> l2Cache.increment(key));
    }
    
    @Override
    public long increment(String key, long delta) {
        return changeRemote(key, () -> l2Cache.increment(key, delta));
    }
    
    @Override
    public long decrement(String key) {
        return changeRemote(key, () -> l2Cache.decrement(key));
    }
    
    @Override
    public long decrement(String key, long delta) {
        return changeRemote(key, () -> l2Cache.decrement(key, delta));
    }
    
    private <T> T changeRemote(String key, Supplier<T> operation) {
        try (var turn = writes.reserveMutation(key)) {
            turn.await();
            try {
                return operation.get();
            } finally {
                // 变更结果不明时也不能保留旧副本。
                invalidateCopies(key);
            }
        }
    }

    // ========== Hash操作（委托给L2缓存） ==========
    
    @Override
    public void hSet(String key, String field, Object value) {
        changeRemote(key, () -> {
            l2Cache.hSet(key, field, value);
            return null;
        });
    }
    
    @Override
    public void hMSet(String key, Map<String, Object> fields) {
        changeRemote(key, () -> {
            l2Cache.hMSet(key, fields);
            return null;
        });
    }
    
    @Override
    public <T> Optional<T> hGet(String key, String field, Class<T> type) {
        return l2Cache.hGet(key, field, type);
    }
    
    @Override
    public Map<String, Object> hGetAll(String key) {
        return l2Cache.hGetAll(key);
    }
    
    @Override
    public long hDelete(String key, String... fields) {
        return changeRemote(key, () -> l2Cache.hDelete(key, fields));
    }
    
    @Override
    public boolean hExists(String key, String field) {
        return l2Cache.hExists(key, field);
    }
    
    @Override
    public long hLen(String key) {
        return l2Cache.hLen(key);
    }
    
    @Override
    public Set<String> hKeys(String key) {
        return l2Cache.hKeys(key);
    }
    
    @Override
    public long hIncrement(String key, String field, long delta) {
        return changeRemote(key, () -> l2Cache.hIncrement(key, field, delta));
    }
    
    // ========== List操作（委托给L2缓存） ==========
    
    @Override
    public long lPush(String key, Object... values) {
        return changeRemote(key, () -> l2Cache.lPush(key, values));
    }
    
    @Override
    public long rPush(String key, Object... values) {
        return changeRemote(key, () -> l2Cache.rPush(key, values));
    }
    
    @Override
    public <T> Optional<T> lPop(String key, Class<T> type) {
        return changeRemote(key, () -> l2Cache.lPop(key, type));
    }
    
    @Override
    public <T> Optional<T> rPop(String key, Class<T> type) {
        return changeRemote(key, () -> l2Cache.rPop(key, type));
    }
    
    @Override
    public <T> List<T> lRange(String key, long start, long end, Class<T> type) {
        return l2Cache.lRange(key, start, end, type);
    }
    
    @Override
    public long lLen(String key) {
        return l2Cache.lLen(key);
    }
    
    // ========== Set操作（委托给L2缓存） ==========
    
    @Override
    public long sAdd(String key, Object... values) {
        return changeRemote(key, () -> l2Cache.sAdd(key, values));
    }
    
    @Override
    public long sRem(String key, Object... values) {
        return changeRemote(key, () -> l2Cache.sRem(key, values));
    }
    
    @Override
    public boolean sIsMember(String key, Object value) {
        return l2Cache.sIsMember(key, value);
    }
    
    @Override
    public <T> Set<T> sMembers(String key, Class<T> type) {
        return l2Cache.sMembers(key, type);
    }
    
    @Override
    public long sCard(String key) {
        return l2Cache.sCard(key);
    }
    
    // ========== ZSet操作（委托给L2缓存） ==========
    
    @Override
    public boolean zAdd(String key, Object value, double score) {
        return changeRemote(key, () -> l2Cache.zAdd(key, value, score));
    }
    
    @Override
    public long zAdd(String key, Map<Object, Double> values) {
        return changeRemote(key, () -> l2Cache.zAdd(key, values));
    }
    
    @Override
    public <T> List<T> zRange(String key, long start, long end, Class<T> type) {
        return l2Cache.zRange(key, start, end, type);
    }
    
    @Override
    public <T> List<T> zRangeByScore(String key, double minScore, double maxScore, Class<T> type) {
        return l2Cache.zRangeByScore(key, minScore, maxScore, type);
    }
    
    @Override
    public Long zRank(String key, Object value) {
        return l2Cache.zRank(key, value);
    }
    
    @Override
    public Double zScore(String key, Object value) {
        return l2Cache.zScore(key, value);
    }
    
    @Override
    public long zCard(String key) {
        return l2Cache.zCard(key);
    }
    
    // ========== 模式匹配（委托给L2缓存） ==========
    
    @Override
    public Set<String> keys(String pattern) {
        return l2Cache.keys(pattern);
    }
    
    @Override
    public Set<String> scan(String pattern, long count) {
        return l2Cache.scan(pattern, count);
    }
    
    // ========== 异步操作 ==========

    @Override
    public CompletableFuture<Void> setAsync(String key, Object value) {
        checkBusinessValue(value);
        Duration ttl = config.getDefaultTtl();
        boolean writeRemote = config.isL2WriteEnabled();
        return mutateAsync(key, () -> {
            if (!writeRemote) {
                return CompletableFuture.completedFuture(null);
            }
            if (proxy != null && proxy.syncWrite()) {
                return CompletableFuture.runAsync(() -> writeProxy(key, value, ttl));
            }
            return l2Cache instanceof AsyncTtlCache backend && asyncTtl
                    ? backend.setAsync(key, value, ttl) : l2Cache.setAsync(key, value);
        }, (ignored, start) -> {
            if (writeRemote && !publishAsync) {
                evictCopy(key);
            } else {
                storeLocal(key, value, ttl, start.version(), start.nanos());
            }
            return null;
        });
    }

    @Override
    public <T> CompletableFuture<Optional<T>> getAsync(String key, Class<T> type) {
        return CompletableFuture.supplyAsync(() -> get(key, type));
    }

    @Override
    public CompletableFuture<Boolean> deleteAsync(String key) {
        boolean remote = config.isL2WriteEnabled();
        return mutateAsync(key,
                () -> {
                    if (!remote) return CompletableFuture.completedFuture(false);
                    if (proxy != null && proxy.syncDelete()) {
                        return CompletableFuture.supplyAsync(() -> l2Cache.delete(key));
                    }
                    return l2Cache.deleteAsync(key);
                },
                (deleted, start) -> {
                    if (!remote) {
                        return evictLocal(key);
                    }
                    evictCopy(key);
                    if (deleted == null) {
                        throw new IllegalStateException("二级缓存未确认删除结果");
                    }
                    return deleted;
                });
    }

    private record WriteStart(long version, long nanos) {}

    private <T> CompletableFuture<T> mutateAsync(String key, Supplier<CompletableFuture<T>> remote,
                                                 BiFunction<T, WriteStart, T> local) {
        var turn = writes.reserveMutation(key);
        // 无前序操作时立即提交。排队时异步唤醒，避免已完成的二级 Future 递归释放整条队列。
        CompletableFuture<T> internal = turn.previous.thenComposeAsync(ignored -> {
            var start = new WriteStart(stripe(key).version, System.nanoTime());
            CompletableFuture<T> submitted;
            try {
                submitted = Objects.requireNonNull(remote.get());
            } catch (Throwable error) {
                submitted = CompletableFuture.failedFuture(error);
            }
            return submitted.handle((value, error) -> {
                // runAsync 已包装执行异常，后续清理失败应附加在原始异常上。
                if (error instanceof CompletionException && error.getCause() != null) {
                    error = error.getCause();
                }
                T result = null;
                try {
                    if (error == null) {
                        result = local.apply(value, start);
                    } else {
                        evictLocal(key);
                    }
                } catch (Throwable failure) {
                    error = combine(error, failure);
                }
                broadcastEvict(key);
                if (error != null) {
                    throw new CompletionException(error);
                }
                return result;
            });
        }, turn.previous.isDone() ? Runnable::run : ForkJoinPool.commonPool())
                .whenComplete((result, error) -> turn.close());
        // 外部取消、超时或主动完成不能取消内部回调或提前放行下一次写入。
        return internal.copy();
    }

    private static Throwable combine(Throwable primary, Throwable failure) {
        if (primary == null) {
            return failure;
        }
        if (primary != failure) {
            primary.addSuppressed(failure);
        }
        return primary;
    }

    // ========== 管理操作 ==========
    
    @Override
    public void clear() {
        try (var turn = writes.reserveClear()) {
            turn.await();
            RuntimeException remoteFailure = null;
            try {
                if (config.isL2WriteEnabled()) {
                    l2Cache.clear();
                }
            } catch (RuntimeException failure) {
                remoteFailure = failure;
            }
            try {
                clearLocal();
            } catch (RuntimeException failure) {
                if (remoteFailure != null) {
                    combine(remoteFailure, failure);
                } else if (config.isL2WriteEnabled() && !config.isL1WriteEnabled() && !config.isL1WriteBackEnabled()) {
                    // 只读 L1 的清理不能改变已完成的远端操作结果。
                    log.error("清理只读本地缓存失败", failure);
                } else {
                    throw failure;
                }
            } finally {
                broadcastClear();
            }
            if (remoteFailure != null) {
                throw remoteFailure;
            }

            // 重置统计信息
            l1HitCount = 0;
            l2HitCount = 0;
            missCount = 0;
            totalRequestCount = 0;
            
            log.info("Multi-level cache cleared");
        } catch (Exception e) {
            log.error("Error clearing multi-level cache", e);
            throw new RuntimeException("Failed to clear cache", e);
        }
    }
    
    @Override
    public CacheStats getStats() {
        return new MultiLevelCacheStats();
    }
    
    @Override
    public String getName() {
        return "MultiLevelCache[L1:" + l1Cache.getName() + ",L2:" + l2Cache.getName() + "]";
    }
    
    @Override
    public boolean isAvailable() {
        boolean l1Available = l1Cache.isAvailable();
        boolean l2Available = l2Cache.isAvailable();
        
        // 至少有一个缓存可用即认为可用
        return l1Available || l2Available;
    }
    
    /**
     * 获取L1缓存的过期时间（通常比L2短）
     */
    private Duration getL1Duration(Duration originalDuration) {
        if (originalDuration == null) {
            return config.getL1DefaultTtl();
        }
        
        // L1缓存时间为原时间的一定比例
        long originalMillis = originalDuration.toMillis();
        long l1Millis = (long) (originalMillis * config.getL1TtlRatio());
        long minimumMillis = config.getL1MinTtl().toMillis();
        return Duration.ofMillis(Math.min(originalMillis, Math.max(l1Millis, minimumMillis)));
    }
    
    /**
     * 多级缓存统计信息
     */
    public class MultiLevelCacheStats implements CacheStats {
        
        @Override
        public long getHitCount() {
            return l1HitCount + l2HitCount;
        }
        
        @Override
        public long getMissCount() {
            return missCount;
        }
        
        @Override
        public double getHitRate() {
            if (totalRequestCount == 0) {
                return 0.0;
            }
            return (double) getHitCount() / totalRequestCount;
        }
        
        @Override
        public long getSize() {
            return l1Cache.getStats().getSize() + l2Cache.getStats().getSize();
        }
        
        @Override
        public long getEvictionCount() {
            return l1Cache.getStats().getEvictionCount() + l2Cache.getStats().getEvictionCount();
        }
        
        /**
         * 获取L1缓存命中次数
         */
        public long getL1HitCount() {
            return l1HitCount;
        }
        
        /**
         * 获取L2缓存命中次数
         */
        public long getL2HitCount() {
            return l2HitCount;
        }
        
        /**
         * 获取L1缓存命中率
         */
        public double getL1HitRate() {
            if (totalRequestCount == 0) {
                return 0.0;
            }
            return (double) l1HitCount / totalRequestCount;
        }
        
        /**
         * 获取L2缓存命中率
         */
        public double getL2HitRate() {
            if (totalRequestCount == 0) {
                return 0.0;
            }
            return (double) l2HitCount / totalRequestCount;
        }
        
        /**
         * 获取总请求数
         */
        public long getTotalRequestCount() {
            return totalRequestCount;
        }
    }
    
    /**
     * 清除L1缓存
     */
    public void clearL1() {
        try (var turn = writes.reserveClear()) {
            turn.await();
            clearLocal();
        }
    }
    
    /**
     * 清除L2缓存
     */
    public void clearL2() {
        if (config.isL2WriteEnabled()) {
            try (var turn = writes.reserveClear()) {
                turn.await();
                l2Cache.clear();
                log.info("L2 cache cleared");
            }
        }
    }
    
    // ========== 跨节点失效（CD-10） ==========
    
    /**
     * 注入跨节点失效广播器（由自动配置在 multi-level + Redis 场景调用）
     */
    public void setInvalidationBroadcaster(CacheInvalidationBroadcaster broadcaster) {
        this.invalidationBroadcaster = broadcaster;
        log.info("Cache invalidation broadcaster attached: {}", broadcaster.getClass().getSimpleName());
    }
    
    /**
     * 处理其他节点的失效广播: 仅驱逐本地 L1, 不回发广播（否则消息风暴）
     */
    public void onRemoteEvict(String key) {
        writes.invalidate(key);
        evictLocal(key);
    }
    
    /**
     * 处理其他节点的清空广播: 仅清空本地 L1, 不回发广播
     */
    public void onRemoteClear() {
        writes.invalidateAll();
        clearLocal();
    }
    
    /**
     * 写路径广播失效通知（尽力而为, 失败不影响本地结果）
     */
    private void broadcastEvict(String key) {
        CacheInvalidationBroadcaster broadcaster = this.invalidationBroadcaster;
        if (broadcaster != null) {
            try {
                broadcaster.publishEvict(key);
            } catch (RuntimeException e) {
                log.warn("广播失效失败: key={}", key, e);
            }
        }
    }

    private void broadcastClear() {
        CacheInvalidationBroadcaster broadcaster = this.invalidationBroadcaster;
        if (broadcaster != null) {
            try {
                broadcaster.publishClear();
            } catch (RuntimeException e) {
                log.warn("广播清空失败", e);
            }
        }
    }
    
    /**
     * 获取L1缓存管理器
     */
    public CacheManager getL1Cache() {
        return l1Cache;
    }
    
    /**
     * 获取L2缓存管理器
     */
    public CacheManager getL2Cache() {
        return l2Cache;
    }
    
    /**
     * 获取配置
     */
    public MultiLevelCacheConfig getConfig() {
        return config;
    }
}
