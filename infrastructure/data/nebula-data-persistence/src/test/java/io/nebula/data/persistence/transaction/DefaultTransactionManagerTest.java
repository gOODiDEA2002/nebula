package io.nebula.data.persistence.transaction;

import io.nebula.data.persistence.readwrite.DataSourceContextHolder;
import io.nebula.data.persistence.readwrite.DataSourceType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultTransactionManagerTest {

    private DataSourceTransactionManager spring;
    private DefaultTransactionManager manager;
    private JdbcTemplate jdbc;
    private DeclarativeService service;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        spring = new DataSourceTransactionManager(dataSource);
        manager = new DefaultTransactionManager(spring, Runnable::run);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table records (id int primary key)");
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(spring);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var factory = new ProxyFactory(new DeclarativeService(jdbc, manager));
        factory.addAdvice(advice);
        service = (DeclarativeService) factory.getProxy();
    }

    @AfterEach
    void shutdown() {
        jdbc.execute("shutdown");
    }

    @Test
    void beginCommitAndRollbackErrorsRestoreOuterReadRoute() {
        var failing = new DataSourceTransactionManager(spring.getDataSource()) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                throw new TransactionSystemException("提交失败");
            }
            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                super.doRollback(status);
                throw new IllegalStateException("回滚失败");
            }
        };
        var tx = new DefaultTransactionManager(failing, Runnable::run);
        try (var ignored = DataSourceContextHolder.use("other", DataSourceType.READ, false)) {
            var mandatory = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_MANDATORY);
            assertThatThrownBy(() -> tx.beginTransaction(mandatory))
                    .isInstanceOf(IllegalTransactionStateException.class);
            assertThat(DataSourceContextHolder.isRead()).isTrue();
            var first = tx.beginTransaction();
            assertThat(DataSourceContextHolder.isRead()).isFalse();
            assertThatThrownBy(() -> tx.commit(first)).hasMessage("提交失败");
            assertThat(DataSourceContextHolder.isRead()).isTrue();
            var second = tx.beginTransaction();
            assertThatThrownBy(() -> tx.rollback(second)).hasMessage("回滚失败");
            assertThat(DataSourceContextHolder.isRead()).isTrue();
            assertThatThrownBy(() -> tx.executeInTransaction(status -> {})).hasMessage("提交失败");
            assertThat(DataSourceContextHolder.isRead()).isTrue();
            assertThat(DataSourceContextHolder.getClusterName()).isEqualTo("other");
            assertThat(tx.getCurrentTransactionStatus()).isNull();
        }
        assertThat(DataSourceContextHolder.getClusterName()).isNull();
    }

    @Test
    void manualStatusIsLocalToItsManagerAndCannotBeReused() {
        var another = new DefaultTransactionManager(spring, Runnable::run);
        var status = manager.beginTransaction();
        assertThat(another.getCurrentTransactionStatus()).isNull();
        assertThatThrownBy(() -> another.commit(status)).isInstanceOf(IllegalStateException.class);
        manager.rollback(status);
        assertThatThrownBy(() -> manager.commit(status)).isInstanceOf(IllegalStateException.class);
        assertOutsideTransaction();
    }

    @Test
    void managerMarksActualCallbackStatusAndRestoresIt() {
        manager.executeInTransaction(status -> {
            jdbc.update("insert into records values (1)");
            manager.setRollbackOnly();
        });
        assertThat(ids()).isEmpty();
        boolean rollbackOnly = manager.executeInTransaction(status -> {
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(status);
            jdbc.update("insert into records values (2)");
            manager.setRollbackOnly();
            assertThat(status.isRollbackOnly()).isTrue();
            return manager.isRollbackOnly();
        });
        assertThat(rollbackOnly).isTrue();
        manager.executeInTransaction(status -> {
            jdbc.update("insert into records values (3)");
        });
        assertThat(ids()).containsExactly(3);
        assertOutsideTransaction();
    }

    @Test
    void readOnlyAndFailurePathsRestoreContext() {
        manager.executeInReadOnlyTransaction(status -> {
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(status);
            assertThat(status.isReadOnly()).isTrue();
            return null;
        });
        assertThatThrownBy(() -> manager.executeInTransactionWithTimeout(status -> {
            jdbc.update("insert into records values (1)");
            throw new Exception("回调异常");
        }, 5)).hasRootCauseMessage("回调异常");
        assertThat(ids()).isEmpty();
        assertOutsideTransaction();
    }

    @Test
    void manualBoundariesRejectOutOfOrderCompletion() {
        TransactionStatus outer = manager.beginTransaction();
        assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        jdbc.update("insert into records values (1)");
        var inner = manager.beginTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW));
        assertThatThrownBy(() -> manager.commit(outer)).isInstanceOf(IllegalStateException.class);
        assertThat(manager.getCurrentTransactionStatus()).isSameAs(inner);
        jdbc.update("insert into records values (2)");
        manager.setRollbackOnly();
        manager.commit(inner);
        assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        manager.commit(outer);
        assertThat(ids()).containsExactly(1);
        var next = manager.beginTransaction();
        manager.rollback(next);
        assertOutsideTransaction();
    }

    @Test
    void requiredAndNestedKeepSpringPropagationRules() {
        assertThatThrownBy(() -> manager.executeInTransaction(outer -> {
            jdbc.update("insert into records values (1)");
            manager.executeInTransaction(inner -> {
                manager.setRollbackOnly();
                return null;
            }, TransactionDefinition.PROPAGATION_REQUIRED);
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        })).isInstanceOf(UnexpectedRollbackException.class);
        assertThat(ids()).isEmpty();
        manager.executeInTransaction(outer -> {
            jdbc.update("insert into records values (2)");
            manager.executeInTransaction(inner -> {
                jdbc.update("insert into records values (3)");
                manager.setRollbackOnly();
                return null;
            }, TransactionDefinition.PROPAGATION_NESTED);
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        });
        assertThat(ids()).containsExactly(2);
    }

    @Test
    void nestedDeclarativeAndProgrammaticBoundariesSelectInnermostStatus() {
        manager.executeInTransaction(outer -> {
            jdbc.update("insert into records values (1)");
            service.rollbackInner();
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
            service.withoutTransaction();
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        });
        service.callProgrammatic();
        assertThat(ids()).containsExactly(1, 3);
        assertOutsideTransaction();
    }

    @Test
    void suspensionDoesNotExposeOuterStatus() {
        manager.executeInTransaction(outer -> {
            manager.executeInTransaction(inner -> {
                assertOutsideTransaction();
                return null;
            }, TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            var external = new TransactionTemplate(spring);
            external.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            external.executeWithoutResult(inner -> {
                assertThat(manager.getCurrentTransactionStatus()).isNull();
                assertThatThrownBy(manager::setRollbackOnly).isInstanceOf(IllegalStateException.class);
            });
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        });
    }

    @Test
    void workerThreadStartsAndClearsItsOwnTransaction() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var async = new DefaultTransactionManager(spring, executor);
            async.executeInTransaction(outer -> {
                TransactionStatus worker = async.executeInTransactionAsync(inner -> {
                    jdbc.update("insert into records values (1)");
                    async.setRollbackOnly();
                    return async.getCurrentTransactionStatus();
                }).get(5, TimeUnit.SECONDS);
                assertThat(worker).isNotSameAs(outer);
                assertThat(worker.isCompleted()).isTrue();
                assertThat(async.getCurrentTransactionStatus()).isSameAs(outer);
            });
            assertThat(executor.submit(async::getCurrentTransactionStatus).get(5, TimeUnit.SECONDS)).isNull();
        }
        assertThat(ids()).isEmpty();
    }

    private List<Integer> ids() {
        return jdbc.queryForList("select id from records order by id", Integer.class);
    }

    private void assertOutsideTransaction() {
        assertThat(manager.getCurrentTransactionStatus()).isNull();
        assertThat(manager.isRollbackOnly()).isFalse();
        assertThatThrownBy(manager::setRollbackOnly).isInstanceOf(IllegalStateException.class);
    }

    static class DeclarativeService {
        private final JdbcTemplate jdbc;
        private final DefaultTransactionManager manager;

        DeclarativeService(JdbcTemplate jdbc, DefaultTransactionManager manager) {
            this.jdbc = jdbc;
            this.manager = manager;
        }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void rollbackInner() {
            jdbc.update("insert into records values (2)");
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(TransactionAspectSupport.currentTransactionStatus());
            manager.setRollbackOnly();
        }

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        public void withoutTransaction() {
            assertThat(manager.getCurrentTransactionStatus()).isNull();
            assertThatThrownBy(manager::setRollbackOnly).isInstanceOf(IllegalStateException.class);
        }

        @Transactional
        public void callProgrammatic() {
            var outer = TransactionAspectSupport.currentTransactionStatus();
            jdbc.update("insert into records values (3)");
            manager.executeInTransaction(inner -> {
                assertThat(manager.getCurrentTransactionStatus()).isSameAs(inner);
                jdbc.update("insert into records values (4)");
                manager.setRollbackOnly();
                return null;
            }, TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(manager.getCurrentTransactionStatus()).isSameAs(outer);
        }
    }
}
