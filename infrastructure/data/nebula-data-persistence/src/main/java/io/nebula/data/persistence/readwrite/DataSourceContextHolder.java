package io.nebula.data.persistence.readwrite;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

    /** 在获取连接前处理传播规则。无显式路由且不需要保护写入时保留外层上下文。 */
    public static Scope useTransaction(TransactionDefinition tx, String cluster, DataSourceType type) {
        int propagation = tx == null ? TransactionDefinition.PROPAGATION_SUPPORTS : tx.getPropagationBehavior();
        boolean write = tx != null && !tx.isReadOnly()
                && propagation != TransactionDefinition.PROPAGATION_NOT_SUPPORTED
                && propagation != TransactionDefinition.PROPAGATION_NEVER
                && (propagation != TransactionDefinition.PROPAGATION_SUPPORTS
                        || TransactionSynchronizationManager.isActualTransactionActive());
        if (type == null && !write) {
            return () -> {};
        }
        boolean independent = propagation == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                || propagation == TransactionDefinition.PROPAGATION_NOT_SUPPORTED;
        // 隐式写类型保留上下文约定，动态数据源按所选集群的主库取连接。
        return use(cluster, write && type == DataSourceType.READ ? null : type, independent);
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
