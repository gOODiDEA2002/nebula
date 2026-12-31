package io.nebula.data.persistence.readwrite.aspect;

import io.nebula.data.persistence.readwrite.DataSourceContextHolder;
import io.nebula.data.persistence.readwrite.DataSourceType;
import io.nebula.data.persistence.readwrite.annotation.ReadDataSource;
import io.nebula.data.persistence.readwrite.annotation.WriteDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.AnnotatedElement;

/**
 * 在事务切面取得连接前统一决定集群和读写角色。
 */
@Aspect
@Order(1)
public class ReadWriteDataSourceAspect {

    private final AnnotationTransactionAttributeSource transactions = new AnnotationTransactionAttributeSource(false);

    @Pointcut("@annotation(io.nebula.data.persistence.readwrite.annotation.ReadDataSource) || " +
              "@within(io.nebula.data.persistence.readwrite.annotation.ReadDataSource)")
    public void readDataSourcePointcut() {}

    @Pointcut("@annotation(io.nebula.data.persistence.readwrite.annotation.WriteDataSource) || " +
              "@within(io.nebula.data.persistence.readwrite.annotation.WriteDataSource)")
    public void writeDataSourcePointcut() {}

    @Around("readDataSourcePointcut()")
    public Object aroundReadDataSource(ProceedingJoinPoint joinPoint) throws Throwable {
        return route(joinPoint);
    }

    @Around("writeDataSourcePointcut() && !readDataSourcePointcut()")
    public Object aroundWriteDataSource(ProceedingJoinPoint joinPoint) throws Throwable {
        return route(joinPoint);
    }

    // 上层方法可能只选了读库，下层仅有 @Transactional。取连接前仍须检查写事务。
    @Around("(@annotation(org.springframework.transaction.annotation.Transactional) || " +
            "@within(org.springframework.transaction.annotation.Transactional)) && " +
            "!readDataSourcePointcut() && !writeDataSourcePointcut()")
    public Object guardInheritedRoute(ProceedingJoinPoint joinPoint) throws Throwable {
        if (!DataSourceContextHolder.isRead() && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return joinPoint.proceed();
        }
        return route(joinPoint);
    }

    private Object route(ProceedingJoinPoint joinPoint) throws Throwable {
        Class<?> target = joinPoint.getTarget().getClass();
        var method = AopUtils.getMostSpecificMethod(((MethodSignature) joinPoint.getSignature()).getMethod(), target);
        Selection onType = selection(target);
        Selection selected = selection(method);
        if (selected == null || (onType != null && onType.priority() > selected.priority())) {
            selected = onType;
        }
        var tx = transactions.getTransactionAttribute(method, target);
        int propagation = tx == null ? TransactionDefinition.PROPAGATION_SUPPORTS : tx.getPropagationBehavior();
        boolean independent = propagation == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                || propagation == TransactionDefinition.PROPAGATION_NOT_SUPPORTED;
        boolean writeTransaction = tx != null && !tx.isReadOnly()
                && propagation != TransactionDefinition.PROPAGATION_NOT_SUPPORTED
                && propagation != TransactionDefinition.PROPAGATION_NEVER
                && (propagation != TransactionDefinition.PROPAGATION_SUPPORTS
                        || TransactionSynchronizationManager.isActualTransactionActive());
        if (selected == null && !writeTransaction) {
            return joinPoint.proceed();
        }
        String cluster = selected == null ? DataSourceContextHolder.getClusterName() : selected.cluster();
        DataSourceType type = selected == null ? null : selected.type();
        if (writeTransaction && type == DataSourceType.READ) {
            // 隐式写类型保留原有上下文约定，取连接时仍使用所选集群的主库。
            type = null;
        }
        try (var ignored = DataSourceContextHolder.use(cluster, type, independent)) {
            return joinPoint.proceed();
        }
    }

    private Selection selection(AnnotatedElement element) {
        ReadDataSource read = AnnotatedElementUtils.findMergedAnnotation(element, ReadDataSource.class);
        WriteDataSource write = AnnotatedElementUtils.findMergedAnnotation(element, WriteDataSource.class);
        if (read != null && write != null) {
            throw new IllegalStateException("同一位置不能同时声明读库和写库: " + element);
        }
        if (read != null) {
            return new Selection(read.cluster(), DataSourceType.READ, read.priority());
        }
        return write == null ? null : new Selection(write.cluster(), DataSourceType.WRITE, write.priority());
    }

    private record Selection(String cluster, DataSourceType type, int priority) {
    }
}
