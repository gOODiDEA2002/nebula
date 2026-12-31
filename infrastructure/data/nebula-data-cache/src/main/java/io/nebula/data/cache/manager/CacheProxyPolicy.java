package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.DefaultCacheManager;
import io.nebula.data.cache.manager.impl.LocalCacheManager;
import org.springframework.aop.support.AopUtils;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Proxy;
import java.time.Duration;

/** 只检查代理声明的类型，调用始终保留原代理。继承的内置异步方法会在目标内部自调用。 */
record CacheProxyPolicy(boolean syncDelete, boolean syncWrite, boolean plainWrite, boolean asyncTtl) {
    static CacheProxyPolicy inspect(CacheManager backend) {
        Class<?> runtime = backend.getClass();
        boolean spring = AopUtils.isAopProxy(backend);
        if (!spring && !Proxy.isProxyClass(runtime) && !ClassUtils.isCglibProxyClass(runtime)) {
            return null;
        }
        Class<?> target = spring ? AopUtils.getTargetClass(backend) : ClassUtils.getUserClass(runtime);
        if (Proxy.isProxyClass(target)) {
            // 不透明代理仅暴露接口，保留旧的两参数异步写入。删除必须经公开单键入口。
            return new CacheProxyPolicy(true, false, false, false);
        }
        Class<?> delete = owner(target, "deleteAsync", String.class);
        Class<?> async = owner(target, "setAsync", String.class, Object.class);
        boolean asyncTtl = false;
        if (backend instanceof AsyncTtlCache && AsyncTtlCache.class.isAssignableFrom(target)) {
            Class<?> timed = owner(target, "setAsync", String.class, Object.class, Duration.class);
            asyncTtl = async.isAssignableFrom(timed) && !builtin(timed);
        }
        boolean plain = !builtin(owner(target, "set", String.class, Object.class))
                && builtin(owner(target, "set", String.class, Object.class, Duration.class));
        return new CacheProxyPolicy(builtin(delete), builtin(async) && !asyncTtl, plain, asyncTtl);
    }

    static boolean builtinRead(CacheManager backend) {
        return backend instanceof LocalCacheManager
                && owner(backend.getClass(), "get", String.class, Class.class) == LocalCacheManager.class;
    }

    private static boolean builtin(Class<?> owner) {
        return owner == LocalCacheManager.class || owner == DefaultCacheManager.class;
    }

    private static Class<?> owner(Class<?> target, String name, Class<?>... args) {
        try {
            return target.getMethod(name, args).getDeclaringClass();
        } catch (ReflectiveOperationException | SecurityException failure) {
            throw new IllegalStateException("无法识别缓存扩展入口 " + name, failure);
        }
    }
}
