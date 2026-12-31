package io.nebula.data.persistence.transaction;

import io.nebula.data.persistence.readwrite.DataSourceContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.datasource.JdbcTransactionObjectSupport;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.ResourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * 默认事务管理器实现
 */
@RequiredArgsConstructor
public class DefaultTransactionManager implements TransactionManager {
    
    private final PlatformTransactionManager platformTransactionManager;
    private final Executor taskExecutor;
    
    private final ThreadLocal<Scope> current = new ThreadLocal<>();

    private record Scope(TransactionStatus status, TransactionStatus enclosingAspect, Scope parent,
                         DataSourceContextHolder.Scope manualRoute) {
    }

    // 只取本管理器的声明式边界，避免误用同一线程上其他数据源的事务。
    private abstract static class DeclarativeBoundary extends TransactionAspectSupport {
        static TransactionStatus status(PlatformTransactionManager manager) {
            var info = currentTransactionInfo();
            return info != null && info.hasTransaction() && info.getTransactionManager() == manager
                    ? info.getTransactionStatus() : null;
        }
    }

    private Scope enter(TransactionStatus status, DataSourceContextHolder.Scope manualRoute) {
        Scope scope = new Scope(status, DeclarativeBoundary.status(platformTransactionManager), current.get(), manualRoute);
        current.set(scope);
        return scope;
    }

    private void restore(Scope scope) {
        if (scope.parent() == null) {
            current.remove();
        } else {
            current.set(scope.parent());
        }
    }

    @Override
    public <T> T executeInTransaction(TransactionCallback<T> callback) {
        return executeInTransaction(callback, new DefaultTransactionDefinition());
    }

    @Override
    public void executeInTransaction(TransactionCallbackWithoutResult callback) {
        executeInTransaction(status -> {
            callback.doInTransaction(status);
            return null;
        });
    }

    @Override
    public <T> T executeInReadOnlyTransaction(TransactionCallback<T> callback) {
        var definition = new DefaultTransactionDefinition();
        definition.setReadOnly(true);
        return executeInTransaction(callback, definition);
    }

    @Override
    public <T> T executeInTransaction(TransactionCallback<T> callback, int propagationBehavior) {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setPropagationBehavior(propagationBehavior);
        return executeInTransaction(callback, definition);
    }
    
    @Override
    public <T> T executeInTransactionWithIsolation(TransactionCallback<T> callback, int isolationLevel) {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(isolationLevel);
        return executeInTransaction(callback, definition);
    }
    
    @Override
    public <T> T executeInTransactionWithTimeout(TransactionCallback<T> callback, int timeout) {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setTimeout(timeout);
        return executeInTransaction(callback, definition);
    }
    
    @Override
    public <T> T executeInTransaction(TransactionCallback<T> callback, TransactionDefinition transactionDef) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(platformTransactionManager, transactionDef);
        try (var ignored = route(transactionTemplate)) {
            return transactionTemplate.execute(status -> {
                Scope scope = enter(status, null);
                try {
                    return callback.doInTransaction(status);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    restore(scope);
                }
            });
        }
    }

    private DataSourceContextHolder.Scope route(TransactionDefinition definition) {
        return DataSourceContextHolder.useTransaction(definition, DataSourceContextHolder.getClusterName(), null);
    }
    
    @Override
    public <T> CompletableFuture<T> executeInTransactionAsync(TransactionCallback<T> callback) {
        return CompletableFuture.supplyAsync(() -> executeInTransaction(callback), taskExecutor);
    }
    
    @Override
    public TransactionStatus beginTransaction() {
        return beginTransaction(new DefaultTransactionDefinition());
    }

    @Override
    public TransactionStatus beginTransaction(TransactionDefinition definition) {
        var route = route(definition == null ? TransactionDefinition.withDefaults() : definition);
        try {
            TransactionStatus status = platformTransactionManager.getTransaction(definition);
            enter(status, route);
            return status;
        } catch (RuntimeException | Error failure) {
            route.close();
            throw failure;
        }
    }

    @Override
    public void commit(TransactionStatus status) {
        complete(status, true);
    }

    @Override
    public void rollback(TransactionStatus status) {
        complete(status, false);
    }

    private void complete(TransactionStatus status, boolean commit) {
        Scope scope = current.get();
        if (scope == null || scope.manualRoute() == null || scope.status() != status || status.isCompleted()
                || (status.hasTransaction() ? getCurrentTransactionStatus() != status : isInTransaction())) {
            throw new IllegalStateException("只能按后进先出顺序结束当前线程中本管理器开启的手动事务");
        }
        try {
            if (commit) {
                platformTransactionManager.commit(status);
            } else {
                platformTransactionManager.rollback(status);
            }
        } finally {
            restore(scope);
            scope.manualRoute().close();
        }
    }

    @Override
    public TransactionStatus getCurrentTransactionStatus() {
        if (!isInTransaction()) {
            return null;
        }
        Scope scope = current.get();
        TransactionStatus status = DeclarativeBoundary.status(platformTransactionManager);
        if (scope != null && (status == null || status == scope.enclosingAspect())) {
            status = scope.status();
        }
        if (status == null || !status.hasTransaction() || status.isCompleted()) {
            return null;
        }
        // 外部 TransactionTemplate 也能挂起事务，此时声明式边界和本地栈都不会改变。
        if (platformTransactionManager instanceof ResourceTransactionManager manager
                && status instanceof DefaultTransactionStatus springStatus
                && springStatus.getTransaction() instanceof JdbcTransactionObjectSupport jdbc) {
            Object resource = TransactionSynchronizationManager.getResource(manager.getResourceFactory());
            if (!jdbc.hasConnectionHolder() || jdbc.getConnectionHolder() != resource) {
                return null;
            }
        }
        return status;
    }

    @Override
    public boolean isInTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive();
    }

    @Override
    public void setRollbackOnly() {
        TransactionStatus status = getCurrentTransactionStatus();
        if (status == null) {
            throw new IllegalStateException("当前没有可标记回滚的事务");
        }
        status.setRollbackOnly();
    }

    @Override
    public boolean isRollbackOnly() {
        TransactionStatus status = getCurrentTransactionStatus();
        return status != null && status.isRollbackOnly();
    }

    @Override
    public Object createSavepoint(String name) {
        // Spring的TransactionStatus提供保存点功能，但需要在事务中调用
        throw new UnsupportedOperationException("创建保存点需要在事务回调中使用TransactionStatus");
    }
    
    @Override
    public void rollbackToSavepoint(Object savepoint) {
        throw new UnsupportedOperationException("回滚到保存点需要在事务回调中使用TransactionStatus");
    }
    
    @Override
    public void releaseSavepoint(Object savepoint) {
        throw new UnsupportedOperationException("释放保存点需要在事务回调中使用TransactionStatus");
    }
}
