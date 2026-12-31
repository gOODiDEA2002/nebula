package io.nebula.data.persistence.readwrite;

import java.util.function.Supplier;

/**
 * 线程内的读写路由，嵌套调用退出后恢复上层集群和读写类型。
 */
public class DataSourceContextHolder {

    private static final ThreadLocal<Route> CONTEXT = new ThreadLocal<>();

    record Route(String cluster, DataSourceType type) {
    }

    public static void setDataSourceType(DataSourceType dataSourceType) {
        if (dataSourceType != null) {
            CONTEXT.set(resolve(getClusterName(), dataSourceType, false));
        }
    }

    public static DataSourceType getDataSourceType() {
        Route route = CONTEXT.get();
        return route == null ? null : route.type();
    }

    public static String getClusterName() {
        Route route = CONTEXT.get();
        return route == null ? null : route.cluster();
    }

    public static void clearDataSourceType() {
        CONTEXT.remove();
    }

    public static void setRead() {
        setDataSourceType(DataSourceType.READ);
    }

    public static void setWrite() {
        setDataSourceType(DataSourceType.WRITE);
    }

    public static boolean isRead() {
        return DataSourceType.READ == getDataSourceType();
    }

    public static boolean isWrite() {
        return DataSourceType.WRITE == getDataSourceType();
    }

    public static Scope use(String cluster, DataSourceType type, boolean independent) {
        Route previous = CONTEXT.get();
        CONTEXT.set(resolve(cluster, type, independent));
        return () -> {
            if (previous == null) {
                CONTEXT.remove();
            } else {
                CONTEXT.set(previous);
            }
        };
    }

    private static Route resolve(String cluster, DataSourceType type, boolean independent) {
        Route bound = independent ? null : DynamicDataSource.boundRoute();
        if (bound == null) {
            return new Route(cluster, type);
        }
        if (cluster != null && !cluster.equals(bound.cluster())) {
            throw new IllegalStateException("当前事务已绑定集群 " + bound.cluster() + "，无法切换到 " + cluster);
        }
        if (type != DataSourceType.READ && bound.type() == DataSourceType.READ) {
            throw new IllegalStateException("当前事务已绑定集群 " + bound.cluster() + " 的从库，无法切换为写操作");
        }
        return bound;
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static <T> T executeRead(Supplier<T> supplier) {
        try (var ignored = use(getClusterName(), DataSourceType.READ, false)) {
            return supplier.get();
        }
    }

    public static <T> T executeWrite(Supplier<T> supplier) {
        try (var ignored = use(getClusterName(), DataSourceType.WRITE, false)) {
            return supplier.get();
        }
    }

    public static void executeRead(Runnable runnable) {
        executeRead(() -> {
            runnable.run();
            return null;
        });
    }

    public static void executeWrite(Runnable runnable) {
        executeWrite(() -> {
            runnable.run();
            return null;
        });
    }

    public static String getContextInfo() {
        return String.format("Thread: %s, DataSourceType: %s, Cluster: %s",
                Thread.currentThread().getName(), getDataSourceType(), getClusterName());
    }
}
