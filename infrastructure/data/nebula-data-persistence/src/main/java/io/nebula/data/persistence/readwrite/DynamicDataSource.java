package io.nebula.data.persistence.readwrite;

import io.nebula.data.persistence.readwrite.DataSourceContextHolder.Route;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 动态数据源路由器
 * 根据当前线程的数据源上下文动态选择数据源
 * 
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
public class DynamicDataSource extends AbstractRoutingDataSource {
    
    private final ReadWriteDataSourceManager readWriteManager;
    private final String clusterName;
    // Spring 开启事务时先取连接，再绑定 ConnectionHolder。以连接为弱键，挂起/恢复时按实际绑定查找。
    private final Map<Connection, Route> routes = Collections.synchronizedMap(new WeakHashMap<>());
    
    public DynamicDataSource(ReadWriteDataSourceManager readWriteManager, String clusterName) {
        this.readWriteManager = readWriteManager;
        this.clusterName = clusterName;
        initializeDataSources();
    }
    
    private String currentCluster() {
        String name = DataSourceContextHolder.getClusterName();
        return name == null ? clusterName : name;
    }

    @Override
    protected Object determineCurrentLookupKey() {
        DataSourceType type = DataSourceContextHolder.getDataSourceType();
        return currentCluster() + "." + (type == null ? DataSourceType.WRITE : type).name().toLowerCase(Locale.ROOT);
    }

    @Override
    protected DataSource determineTargetDataSource() {
        return readWriteManager.resolve(currentCluster(), DataSourceContextHolder.getDataSourceType()).dataSource();
    }

    @Override
    public Connection getConnection() throws SQLException {
        return connect(DataSource::getConnection);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return connect(source -> source.getConnection(username, password));
    }

    private Connection connect(ConnectionFactory factory) throws SQLException {
        String cluster = currentCluster();
        var target = readWriteManager.resolve(cluster, DataSourceContextHolder.getDataSourceType());
        Connection connection;
        try {
            connection = factory.open(target.dataSource());
        } catch (SQLException replicaFailure) {
            if (target.role() != DataSourceType.READ) {
                throw replicaFailure;
            }
            log.warn("集群 {} 从库取连接失败，改用本集群主库", cluster, replicaFailure);
            target = readWriteManager.resolve(cluster, DataSourceType.WRITE);
            try {
                connection = factory.open(target.dataSource());
            } catch (SQLException masterFailure) {
                masterFailure.addSuppressed(replicaFailure);
                throw masterFailure;
            }
        }
        routes.put(connection, new Route(cluster, target.role()));
        return connection;
    }

    @FunctionalInterface
    private interface ConnectionFactory {
        Connection open(DataSource source) throws SQLException;
    }

    static Route boundRoute() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }
        for (var resource : TransactionSynchronizationManager.getResourceMap().entrySet()) {
            if (resource.getKey() instanceof DynamicDataSource router
                    && resource.getValue() instanceof ConnectionHolder holder) {
                return router.routes.get(holder.getConnection());
            }
        }
        return null;
    }

    /**
     * 初始化数据源映射
     */
    private void initializeDataSources() {
        try {
            Map<Object, Object> targetDataSources = new java.util.HashMap<>();
            
            // 写数据源
            String writeKey = clusterName + ".write";
            DataSource writeDataSource = readWriteManager.getWriteDataSource(clusterName);
            targetDataSources.put(writeKey, writeDataSource);
            
            // 读数据源
            String readKey = clusterName + ".read";
            DataSource readDataSource = readWriteManager.getReadDataSource(clusterName);
            targetDataSources.put(readKey, readDataSource);
            
            // 设置目标数据源
            setTargetDataSources(targetDataSources);
            
            // 设置默认数据源为写数据源
            setDefaultTargetDataSource(writeDataSource);
            
            // 初始化
            afterPropertiesSet();
            
            log.info("Dynamic data source initialized for cluster: {}", clusterName);
            
        } catch (Exception e) {
            log.error("Failed to initialize dynamic data source for cluster: {}", clusterName, e);
            throw new RuntimeException("Dynamic data source initialization failed", e);
        }
    }
    
    /**
     * 刷新数据源映射
     */
    public void refreshDataSources() {
        log.info("Refreshing data sources for cluster: {}", clusterName);
        initializeDataSources();
    }
    
    /**
     * 获取集群名称
     */
    public String getClusterName() {
        return clusterName;
    }
}
