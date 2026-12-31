package io.nebula.rpc.core.context;

import java.util.concurrent.Callable;
import java.util.function.LongSupplier;

/**
 * RPC 上下文持有者
 * 使用 ThreadLocal 传递 RPC 调用上下文信息
 * 
 * @author Nebula Framework
 * @since 2.0.0
 */
public class RpcContextHolder {
    
    private static final ThreadLocal<String> SERVICE_NAME_HOLDER = new ThreadLocal<>();
    
    private static final ThreadLocal<LongSupplier> ATTEMPT = new ThreadLocal<>();

    /** 由异步执行管理器控制重试；超时时间包含前面尝试和等待的耗时。 */
    public static <T> T singleAttempt(LongSupplier remainingNanos, Callable<T> call) throws Exception {
        LongSupplier previous = ATTEMPT.get();
        ATTEMPT.set(remainingNanos);
        try {
            return call.call();
        } finally {
            if (previous == null) {
                ATTEMPT.remove();
            } else {
                ATTEMPT.set(previous);
            }
        }
    }

    public static boolean isSingleAttempt() {
        return ATTEMPT.get() != null;
    }

    public static long remainingNanos() {
        LongSupplier remaining = ATTEMPT.get();
        return remaining == null ? Long.MAX_VALUE : Math.max(0, remaining.getAsLong());
    }

    /**
     * 设置当前线程的服务名
     */
    public static void setServiceName(String serviceName) {
        SERVICE_NAME_HOLDER.set(serviceName);
    }
    
    /**
     * 获取当前线程的服务名
     */
    public static String getServiceName() {
        return SERVICE_NAME_HOLDER.get();
    }
    
    /**
     * 清除当前线程的服务名
     */
    public static void clear() {
        SERVICE_NAME_HOLDER.remove();
    }
}

