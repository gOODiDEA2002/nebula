package io.nebula.data.cache.manager.impl;

import org.springframework.util.ClassUtils;

import java.time.Duration;

/**
 * 单级 Redis 与多级管理器共享的内部派发规则。只有同层或更具体的确认方法
 * 才能替代旧入口，继承内置方法本身并不表示扩展支持新语义。
 */
public final class RedisCacheMethods {
    private static final Class<?> BASE = DefaultCacheManager.class;
    private static final ClassValue<RedisCacheMethods> METHODS = new ClassValue<>() {
        @Override
        protected RedisCacheMethods computeValue(Class<?> type) {
            try {
                return new RedisCacheMethods(ClassUtils.getUserClass(type));
            } catch (ReflectiveOperationException | SecurityException unavailable) {
                return new RedisCacheMethods();
            }
        }
    };

    public static RedisCacheMethods of(DefaultCacheManager redis) {
        return METHODS.get(redis.getClass());
    }

    private final boolean confirmedWrite;
    private final boolean nativeFill;
    private final boolean customRead;
    private final boolean snapshot;
    private final boolean strictSnapshot;
    private final boolean asyncTtl;
    private final boolean publishAsync;
    final boolean customDelete;
    final boolean confirmedDelete;
    final boolean plainOverride;
    final boolean timedOverride;
    final boolean conditionalFill;
    final boolean customAsyncTtl;

    private RedisCacheMethods(Class<?> user) throws NoSuchMethodException {
        Class<?> plain = user.getMethod("set", String.class, Object.class).getDeclaringClass();
        Class<?> timed = writer(user, "set");
        Class<?> confirmed = writer(user, "setConfirmed");
        Class<?> fill = writer(user, "fillIfAbsent");
        Class<?> legacy = user.getMethod("setAsync", String.class, Object.class).getDeclaringClass();
        Class<?> async = writer(user, "setAsync");
        Class<?> reader = user.getMethod("get", String.class, Class.class).getDeclaringClass();
        Class<?> regular = user.getMethod("getWithTtl", String.class, Class.class).getDeclaringClass();
        Class<?> strict = user.getMethod("getWithTtlConfirmed", String.class, Class.class).getDeclaringClass();

        Class<?> delete = user.getMethod("delete", String.class).getDeclaringClass();
        Class<?> strictDelete = user.getMethod("deleteConfirmed", String.class).getDeclaringClass();
        confirmedDelete = delete.isAssignableFrom(strictDelete);
        customDelete = delete != BASE || strictDelete != BASE;
        confirmedWrite = timed.isAssignableFrom(confirmed);
        nativeFill = confirmed == BASE && fill == BASE;
        conditionalFill = plain.isAssignableFrom(fill) && timed.isAssignableFrom(fill)
                && confirmed.isAssignableFrom(fill);
        plainOverride = !plain.isAssignableFrom(confirmed);
        timedOverride = !confirmedWrite;
        customAsyncTtl = async != BASE;
        // 仅覆盖无期限 set 时，多级缓存通过旧入口委托，不能猜测扩展实际写入的期限。
        asyncTtl = legacy.isAssignableFrom(async) && (customAsyncTtl || timedOverride || !plainOverride);
        publishAsync = asyncTtl && (customAsyncTtl || confirmedWrite);

        customRead = reader != BASE || regular != BASE || strict != BASE;
        snapshot = reader.isAssignableFrom(regular);
        strictSnapshot = reader.isAssignableFrom(strict) && regular.isAssignableFrom(strict);
    }

    private static Class<?> writer(Class<?> user, String method) throws NoSuchMethodException {
        return user.getMethod(method, String.class, Object.class, Duration.class).getDeclaringClass();
    }

    private RedisCacheMethods() {
        confirmedWrite = nativeFill = snapshot = strictSnapshot = asyncTtl = publishAsync = false;
        confirmedDelete = conditionalFill = customAsyncTtl = timedOverride = false;
        plainOverride = customRead = customDelete = true;
    }

    public boolean plainOnly() { return plainOverride && !timedOverride; }
    public boolean conditionalFill() { return conditionalFill; }
    public boolean confirmedWrite() { return confirmedWrite; }
    public boolean nativeFill() { return nativeFill; }
    public boolean customRead() { return customRead; }
    public boolean snapshot() { return snapshot; }
    public boolean strictSnapshot() { return strictSnapshot; }
    public boolean asyncTtl() { return asyncTtl; }
    public boolean publishAsync() { return publishAsync; }
}
