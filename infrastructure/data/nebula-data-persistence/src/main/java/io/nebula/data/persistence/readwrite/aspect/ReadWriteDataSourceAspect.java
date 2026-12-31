package io.nebula.data.persistence.readwrite.aspect;

import io.nebula.data.persistence.readwrite.DataSourceContextHolder;
import org.aopalliance.intercept.MethodInterceptor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;

/**
 * 在事务切面取得连接前统一决定集群和读写角色。
 */
@Aspect
@Order(1)
public class ReadWriteDataSourceAspect {

    private boolean advisorInstalled;
    private TransactionAttributeSource transactions = new AnnotationTransactionAttributeSource(false);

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
        return route(joinPoint);
    }

    // 自动配置走同一个 Advisor。保留 @Around 入口，兼容单独用 AspectJProxyFactory 注册切面。
    public Advisor inheritedRouteAdvisor(TransactionAttributeSource source) {
        if (source != null) {
            transactions = source;
        }
        advisorInstalled = true;
        var pointcut = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> target) {
                return RouteMetadata.of(target).matches(method)
                        || transactions.hasTransactionAttribute(method, target);
            }
        };
        pointcut.setClassFilter(target -> transactions.isCandidateClass(target)
                || RouteMetadata.of(target).hasDeclarations());
        MethodInterceptor guard = invocation -> route(invocation.getMethod(),
                invocation.getThis().getClass(), invocation::proceed);
        var advisor = new DefaultPointcutAdvisor(pointcut, guard);
        advisor.setOrder(1);
        return advisor;
    }

    @FunctionalInterface
    private interface Proceed {
        Object call() throws Throwable;
    }

    private Object route(ProceedingJoinPoint joinPoint) throws Throwable {
        if (advisorInstalled) {
            return joinPoint.proceed();
        }
        return route(((MethodSignature) joinPoint.getSignature()).getMethod(),
                joinPoint.getTarget().getClass(), joinPoint::proceed);
    }

    private Object route(Method invoked, Class<?> target, Proceed next) throws Throwable {
        var selection = RouteMetadata.of(target).select(invoked);
        if (selection == null && !DataSourceContextHolder.isRead()
                && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return next.call();
        }
        var tx = transactions.getTransactionAttribute(invoked, target);
        String cluster = selection == null ? DataSourceContextHolder.getClusterName() : selection.cluster();
        try (var ignored = DataSourceContextHolder.useTransaction(tx, cluster,
                selection == null ? null : selection.type())) {
            return next.call();
        }
    }
}
