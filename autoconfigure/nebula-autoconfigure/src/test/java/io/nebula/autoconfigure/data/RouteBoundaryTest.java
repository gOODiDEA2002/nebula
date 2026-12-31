package io.nebula.autoconfigure.data;

import io.nebula.data.persistence.datasource.DataSourceManager;
import io.nebula.data.persistence.readwrite.DataSourceContextHolder;
import io.nebula.data.persistence.readwrite.DataSourceType;
import io.nebula.data.persistence.readwrite.DynamicDataSource;
import io.nebula.data.persistence.readwrite.annotation.ReadDataSource;
import io.nebula.data.persistence.readwrite.annotation.WriteDataSource;
import io.nebula.data.persistence.transaction.DefaultTransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import javax.sql.DataSource;
import java.util.concurrent.atomic.AtomicInteger;

import static io.nebula.autoconfigure.data.ReadWriteRoutingTest.events;
import static io.nebula.autoconfigure.data.ReadWriteRoutingTest.runner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.transaction.TransactionDefinition.PROPAGATION_NESTED;
import static org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW;
import static org.springframework.transaction.TransactionDefinition.PROPAGATION_SUPPORTS;

class RouteBoundaryTest {
    interface Parent {
        @WriteDataSource(cluster = "other") void explicit();
        @WriteDataSource(cluster = "other") @Transactional void combined();
        @ReadDataSource(cluster = "other") String implemented();
    }

    interface Contract extends Parent, Generic<String> {
        @WriteDataSource(cluster = "other") String conflict();
        @ReadDataSource(cluster = "other", description = "甲") String described();
        @ReadDataSource(cluster = "other", force = true) String reserved();
        @ReadDataSource(priority = 1) String priorityConflict();
        @ReadDataSource String same();
    }

    interface Second {
        @ReadDataSource String conflict();
        @ReadDataSource(cluster = "other", description = "乙") String described();
        @ReadDataSource(cluster = "other", force = false) String reserved();
        @ReadDataSource(priority = 2) String priorityConflict();
        @ReadDataSource String same();
    }

    interface Generic<T> {
        @ReadDataSource(cluster = "other") String generic(T value);
    }

    static class Writer implements Contract, Second {
        final JdbcTemplate jdbc;
        Writer(DataSource source) { this.jdbc = new JdbcTemplate(source); }
        public void explicit() { jdbc.update("insert into events values (1)"); }
        public void combined() { jdbc.update("insert into events values (2)"); }
        @WriteDataSource public String implemented() { return url(jdbc); }
        public String conflict() { return url(jdbc); }
        public String described() { return url(jdbc); }
        public String reserved() { return url(jdbc); }
        public String priorityConflict() { return url(jdbc); }
        public String same() { return url(jdbc); }
        public String generic(String value) { return url(jdbc); }
    }

    @ReadDataSource(cluster = "other", priority = 2)
    interface Reader {
        String read();
        @WriteDataSource(priority = 1) String typeWins();
        @WriteDataSource(priority = 2) String methodWins();
    }

    static class Reads implements Reader {
        final JdbcTemplate jdbc;
        Reads(DataSource source) { this.jdbc = new JdbcTemplate(source); }
        public String read() { return url(jdbc); }
        public String typeWins() { return url(jdbc); }
        public String methodWins() { return url(jdbc); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableAspectJAutoProxy
    static class Interfaces {
        @Bean PlatformTransactionManager manager(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean Contract contract(DataSource source) { return new Writer(source); }
        @Bean Reader reader(DataSource source) { return new Reads(source); }
        @Bean Child child(DataSource db) { return new ChildImpl(db); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class Classes extends Interfaces {}

    private static String url(JdbcTemplate jdbc) {
        return jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getURL());
    }

    private static void prepare(DataSourceManager sources) {
        for (String name : sources.getDataSourceNames()) {
            new JdbcTemplate(sources.getDataSource(name)).execute("create table events (id int)");
        }
    }

    @ParameterizedTest
    @ValueSource(classes = {Interfaces.class, Classes.class})
    void inheritedAnnotationsSelectPhysicalTargetsWithoutAnOuterRoute(Class<?> configuration) {
        runner(configuration).run(context -> {
            var writer = context.getBean(Contract.class);
            assertThat(AopUtils.isJdkDynamicProxy(writer)).isEqualTo(configuration == Interfaces.class);
            var sources = context.getBean(DataSourceManager.class);
            prepare(sources);
            writer.explicit();
            writer.combined();
            try (var ignored = DataSourceContextHolder.use("other", DataSourceType.READ, false)) {
                writer.explicit();
                writer.combined();
                assertThatThrownBy(writer::conflict).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Contract").hasMessageContaining("Second").hasMessageContaining("conflict");
                assertThat(DataSourceContextHolder.isRead()).isTrue();
            }
            assertThat(events(sources, "othermaster")).containsExactly(1, 1, 2, 2);
            assertThat(events(sources, "defaultmaster")).isEmpty();
            assertThat(events(sources, "defaultreader")).isEmpty();
            assertThat(events(sources, "otherreader")).isEmpty();
            assertThat(context.getBean(Child.class).source()).isEqualTo("jdbc:h2:mem:othermaster");
            assertThat(writer.same()).isEqualTo("jdbc:h2:mem:defaultreader");
            assertThat(writer.implemented()).isEqualTo("jdbc:h2:mem:defaultmaster");
            assertThat(writer.generic("test")).isEqualTo("jdbc:h2:mem:otherreader");
            var reader = context.getBean(Reader.class);
            assertThat(reader.read()).isEqualTo("jdbc:h2:mem:otherreader");
            assertThat(reader.typeWins()).isEqualTo("jdbc:h2:mem:otherreader");
            assertThat(reader.methodWins()).isEqualTo("jdbc:h2:mem:defaultmaster");
            assertThat(DataSourceContextHolder.getClusterName()).isNull();
        });
    }

    @ParameterizedTest
    @ValueSource(classes = {Interfaces.class, Classes.class})
    void equalRoutesIgnoreDocumentationAndReservedAttributes(Class<?> configuration) {
        runner(configuration).run(context -> {
            var writer = context.getBean(Contract.class);
            assertThat(writer.described()).isEqualTo("jdbc:h2:mem:otherreader");
            assertThat(writer.reserved()).isEqualTo("jdbc:h2:mem:otherreader");
            assertThatThrownBy(writer::priorityConflict).isInstanceOf(IllegalStateException.class);
            assertThat(DataSourceContextHolder.getClusterName()).isNull();
        });
    }

    interface Base {
        @ReadDataSource String source();
    }

    interface Child extends Base {
        @Override @WriteDataSource(cluster = "other") String source();
    }

    static class BaseImpl implements Base {
        private final JdbcTemplate jdbc;
        BaseImpl(DataSource dataSource) { jdbc = new JdbcTemplate(dataSource); }
        public String source() { return url(jdbc); }
    }

    static class ChildImpl extends BaseImpl implements Child {
        ChildImpl(DataSource source) { super(source); }
    }

    @Test
    void disabledRoutingDoesNotProxyPlainReader() {
        runner(Interfaces.class).withPropertyValues("nebula.data.read-write-separation.aspect-enabled=false")
                .run(context -> assertThat(AopUtils.isAopProxy(context.getBean(Reader.class))).isFalse());
    }

    @ParameterizedTest
    @ValueSource(classes = {Interfaces.class, Classes.class})
    void programmaticWritesProtectInheritedAndBoundReplicaRoutes(Class<?> configuration) {
        runner(configuration).run(context -> {
            var tx = context.getBean(DefaultTransactionManager.class);
            var sources = context.getBean(DataSourceManager.class);
            prepare(sources);
            var jdbc = new JdbcTemplate(context.getBean(DynamicDataSource.class));
            var calls = new AtomicInteger();
            try (var ignored = DataSourceContextHolder.use("other", DataSourceType.READ, false)) {
                tx.executeInTransaction(status -> { jdbc.update("insert into events values (3)"); });
                var write = tx.beginTransaction();
                jdbc.update("insert into events values (4)");
                var independent = tx.beginTransaction(new DefaultTransactionDefinition(PROPAGATION_REQUIRES_NEW));
                assertThatThrownBy(() -> tx.commit(write)).isInstanceOf(IllegalStateException.class);
                assertThat(DataSourceContextHolder.isRead()).isFalse();
                tx.rollback(independent);
                assertThat(DataSourceContextHolder.isRead()).isFalse();
                tx.commit(write);
                assertThat(url(jdbc)).isEqualTo("jdbc:h2:mem:otherreader");
                tx.executeInTransaction(status -> {
                    assertThat(url(jdbc)).isEqualTo("jdbc:h2:mem:otherreader");
                    return null;
                }, PROPAGATION_SUPPORTS);
                tx.executeInReadOnlyTransaction(status -> {
                    int outer = jdbc.queryForObject("select session_id()", Integer.class);
                    assertThat(url(jdbc)).isEqualTo("jdbc:h2:mem:otherreader");
                    assertThatThrownBy(tx::beginTransaction).isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> tx.executeInTransaction(s -> calls.incrementAndGet(), PROPAGATION_NESTED))
                            .isInstanceOf(IllegalStateException.class);
                    var inner = tx.beginTransaction(new DefaultTransactionDefinition(PROPAGATION_REQUIRES_NEW));
                    jdbc.update("insert into events values (5)");
                    tx.commit(inner);
                    assertThat(url(jdbc)).isEqualTo("jdbc:h2:mem:otherreader");
                    assertThat(jdbc.queryForObject("select session_id()", Integer.class)).isEqualTo(outer);
                    return null;
                });
                assertThat(calls.get()).isZero();
                assertThat(DataSourceContextHolder.isRead()).isTrue();
                assertThat(events(sources, "othermaster")).containsExactly(3, 4, 5);
                assertThat(events(sources, "otherreader")).isEmpty();
                assertThat(events(sources, "defaultmaster")).isEmpty();
                assertThat(events(sources, "defaultreader")).isEmpty();
            }
            assertThat(url(jdbc)).isEqualTo("jdbc:h2:mem:defaultmaster");
        });
    }
}
