package io.nebula.autoconfigure.data;

import com.zaxxer.hikari.HikariDataSource;
import io.nebula.data.persistence.datasource.DataSourceManager;
import io.nebula.data.persistence.readwrite.DataSourceContextHolder;
import io.nebula.data.persistence.readwrite.DynamicDataSource;
import io.nebula.data.persistence.readwrite.annotation.ReadDataSource;
import io.nebula.data.persistence.readwrite.annotation.WriteDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReadWriteRoutingTest {

    private ApplicationContextRunner runner() {
        return runner(Config.class);
    }

    private ApplicationContextRunner runner(Class<?> configuration) {
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataPersistenceAutoConfiguration.class,
                        ReadWriteDataSourceAutoConfiguration.class))
                .withUserConfiguration(configuration)
                .withPropertyValues("nebula.data.persistence.enabled=true",
                        "nebula.data.persistence.mapper-packages=probe.nothing",
                        "nebula.data.persistence.primary=defaultmaster",
                        "nebula.data.read-write-separation.enabled=true",
                        "nebula.data.read-write-separation.dynamic-routing=true",
                        "nebula.data.read-write-separation.aspect-enabled=true");
        for (String cluster : List.of("default", "other")) {
            String key = "nebula.data.read-write-separation.clusters." + cluster;
            runner = runner.withPropertyValues(key + ".master=" + cluster + "master",
                    key + ".slaves[0]=" + cluster + "reader");
            for (String suffix : List.of("reader", "master")) {
                String name = cluster + suffix;
                String prefix = "nebula.data.persistence.sources." + name;
                runner = runner.withPropertyValues(prefix + ".driver-class-name=org.h2.Driver",
                        prefix + ".url=jdbc:h2:mem:" + name, prefix + ".username=sa");
            }
        }
        return runner;
    }

    @Test
    void annotatedAndProgrammaticCallsSelectActualConnectionsAndRestoreAfterErrors() {
        runner().run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DynamicDataSource.class);
            var service = context.getBean(Service.class);
            assertThat(service.readDefault()).isEqualTo("jdbc:h2:mem:defaultreader");
            assertThat(service.readOther()).isEqualTo("jdbc:h2:mem:otherreader");
            assertThat(service.writeOther()).isEqualTo("jdbc:h2:mem:othermaster");
            assertThat(service.withHelper()).containsExactly("jdbc:h2:mem:otherreader",
                    "jdbc:h2:mem:othermaster", "jdbc:h2:mem:otherreader");
            assertThatThrownBy(service::failing).hasMessage("业务异常");
            assertThat(service.url()).isEqualTo("jdbc:h2:mem:defaultmaster");
            assertThat(DataSourceContextHolder.getDataSourceType()).isNull();
        });
    }

    @Test
    void unavailableReplicaFallsBackOnlyToItsOwnMaster() {
        runner().run(context -> {
            var sources = context.getBean(DataSourceManager.class);
            ((HikariDataSource) sources.getDataSource("otherreader")).close();
            var service = context.getBean(Service.class);
            assertThat(service.readOther()).isEqualTo("jdbc:h2:mem:othermaster");
            assertThat(service.readDefault()).isEqualTo("jdbc:h2:mem:defaultreader");
            ((HikariDataSource) sources.getDataSource("defaultmaster")).close();
            assertThatThrownBy(service::readDefault).hasStackTraceContaining("defaultmaster");
        });
    }

    @Test
    void singleDatabaseSupportsDefaultRouteWithoutEnablingOtherClusters() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataPersistenceAutoConfiguration.class,
                        ReadWriteDataSourceAutoConfiguration.class))
                .withUserConfiguration(Config.class)
                .withPropertyValues("nebula.data.persistence.enabled=true",
                        "nebula.data.persistence.mapper-packages=probe.nothing",
                        "nebula.data.persistence.sources.primary.driver-class-name=org.h2.Driver",
                        "nebula.data.persistence.sources.primary.url=jdbc:h2:mem:single",
                        "nebula.data.persistence.sources.primary.username=sa",
                        "nebula.data.read-write-separation.enabled=true",
                        "nebula.data.read-write-separation.dynamic-routing=true",
                        "nebula.data.read-write-separation.aspect-enabled=true")
                .run(context -> {
                    var service = context.getBean(Service.class);
                    assertThat(service.readDefault()).isEqualTo("jdbc:h2:mem:single");
                    assertThatThrownBy(service::readOther).hasStackTraceContaining("other");
                });
    }

    @Test
    void classAndMethodPrioritiesAreResolvedOnce() {
        runner().run(context -> {
            var service = context.getBean(AnnotatedService.class);
            assertThat(service.classWins()).isEqualTo("jdbc:h2:mem:othermaster");
            assertThat(service.methodWins()).isEqualTo("jdbc:h2:mem:defaultreader");
            assertThatThrownBy(service::conflict).isInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    void missingDisabledAndMisconfiguredClustersCannotUseAnotherMaster() {
        runner().withPropertyValues(
                "nebula.data.read-write-separation.clusters.disabled.enabled=false",
                "nebula.data.read-write-separation.clusters.disabled.master=defaultmaster",
                "nebula.data.read-write-separation.clusters.invalid.master=unknown",
                "nebula.data.read-write-separation.clusters.invalid.slaves[0]=otherreader",
                "nebula.data.read-write-separation.clusters.fallback.master=othermaster",
                "nebula.data.read-write-separation.clusters.fallback.slaves[0]=missing")
                .run(context -> {
                    var service = context.getBean(Service.class);
                    assertThatThrownBy(service::unknown).hasStackTraceContaining("unknown");
                    assertThatThrownBy(service::disabled).hasStackTraceContaining("disabled");
                    assertThatThrownBy(service::invalid).hasStackTraceContaining("invalid");
                    assertThat(service.fallback()).isEqualTo("jdbc:h2:mem:othermaster");
                    assertThat(service.url()).isEqualTo("jdbc:h2:mem:defaultmaster");
                });
    }

    @Test
    void plainTransactionalWriterDoesNotInheritAReplicaFromItsCaller() {
        runner().run(context -> {
            var outer = context.getBean(Outer.class);
            var sources = context.getBean(DataSourceManager.class);
            for (String name : sources.getDataSourceNames()) {
                new JdbcTemplate(sources.getDataSource(name)).execute("create table events (id int)");
            }
            assertThat(outer.startWriteWithinReadRoute()).isEqualTo("jdbc:h2:mem:othermaster");
            assertThatThrownBy(outer::joinWriteFromReplica).isInstanceOf(IllegalStateException.class);
            assertThat(events(sources, "othermaster")).containsExactly(8);
            assertThat(events(sources, "otherreader")).isEmpty();
            assertThat(events(sources, "defaultmaster")).isEmpty();
            assertThat(context.getBean(Service.class).supportsRead()).isEqualTo("jdbc:h2:mem:otherreader");
        });
    }

    @Test
    void transactionUsesBoundRoleAndRestoresOuterConnectionAfterRequiresNew() {
        runner().run(context -> {
            var service = context.getBean(Service.class);
            var outer = context.getBean(Outer.class);
            var sources = context.getBean(DataSourceManager.class);
            for (String name : sources.getDataSourceNames()) {
                new JdbcTemplate(sources.getDataSource(name)).execute("create table events (id int)");
            }
            assertThat(service.forcedWrite()).isEqualTo("jdbc:h2:mem:othermaster");
            assertThat(outer.readOnly()).isEqualTo("jdbc:h2:mem:otherreader");
            assertThat(outer.write()).containsExactly("jdbc:h2:mem:othermaster",
                    "jdbc:h2:mem:defaultmaster", "jdbc:h2:mem:othermaster");
            assertThat(events(sources, "othermaster")).containsExactly(1, 3);
            assertThat(events(sources, "defaultmaster")).containsExactly(2);
            assertThat(events(sources, "defaultreader")).isEmpty();
            assertThat(events(sources, "otherreader")).isEmpty();
            assertThat(service.url()).isEqualTo("jdbc:h2:mem:defaultmaster");
        });
    }

    @Test
    void programmaticTransactionKeepsItsPhysicalConnectionWhenCallingAnnotatedMethods() {
        runner().run(context -> {
            var service = context.getBean(Service.class);
            var transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            transaction.executeWithoutResult(status -> {
                assertThatThrownBy(service::readOther).isInstanceOf(IllegalStateException.class);
                assertThat(service.readDefault()).isEqualTo("jdbc:h2:mem:defaultmaster");
            });
            DataSourceContextHolder.executeRead(() -> transaction.executeWithoutResult(status -> {
                assertThatThrownBy(service::writeDefault).isInstanceOf(IllegalStateException.class);
            }));
        });
    }

    private List<Integer> events(DataSourceManager sources, String name) {
        return new JdbcTemplate(sources.getDataSource(name)).queryForList("select id from events order by id", Integer.class);
    }

    @Test
    void inheritedReadRouteHonorsTransactionMetadataForBothProxyTypes() {
        for (Class<?> config : List.of(InterfaceConfig.class, ClassConfig.class)) {
            runner(config).run(context -> {
                var writer = context.getBean(Writer.class);
                var sources = context.getBean(DataSourceManager.class);
                assertThat(org.springframework.aop.support.AopUtils.isJdkDynamicProxy(writer))
                        .isEqualTo(config == InterfaceConfig.class);
                for (String name : sources.getDataSourceNames()) {
                    new JdbcTemplate(sources.getDataSource(name)).execute("create table events (id int)");
                }
                try (var ignored = DataSourceContextHolder.use("other",
                        io.nebula.data.persistence.readwrite.DataSourceType.READ, false)) {
                    writer.onInterface();
                    writer.composed();
                    assertThatThrownBy(writer::rollback).isInstanceOf(IllegalArgumentException.class);
                    assertThat(DataSourceContextHolder.isRead()).isTrue();
                    var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
                    tx.setReadOnly(true);
                    tx.executeWithoutResult(status -> {
                        assertThatThrownBy(writer::onInterface).isInstanceOf(IllegalStateException.class);
                        writer.independent();
                        assertThat(DataSourceContextHolder.isRead()).isTrue();
                    });
                }
                assertThat(events(sources, "otherreader")).isEmpty();
                assertThat(events(sources, "othermaster")).containsExactly(1, 2, 4);
                assertThat(events(sources, "defaultmaster")).isEmpty();
            });
        }
    }

    @Transactional
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @interface WriteTransaction {}

    interface Writer {
        @Transactional void onInterface();
        void composed();
        void rollback();
        @Transactional(propagation = Propagation.REQUIRES_NEW) void independent();
    }

    static class WriterImpl implements Writer {
        private final JdbcTemplate jdbc;
        WriterImpl(DataSource ds) { jdbc = new JdbcTemplate(ds); }
        public void onInterface() { jdbc.update("insert into events values (1)"); }
        @WriteTransaction public void composed() { jdbc.update("insert into events values (2)"); }
        @WriteTransaction public void rollback() {
            jdbc.update("insert into events values (3)");
            throw new IllegalArgumentException();
        }
        public void independent() { jdbc.update("insert into events values (4)"); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableAspectJAutoProxy
    static class InterfaceConfig {
        @Bean PlatformTransactionManager manager(DataSource db) { return new DataSourceTransactionManager(db); }
        @Bean Writer writer(DataSource db) { return new WriterImpl(db); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class ClassConfig extends InterfaceConfig {}

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableTransactionManagement
    static class Config {
        @Bean PlatformTransactionManager manager(DataSource db) { return new DataSourceTransactionManager(db); }
        @Bean Service service(DataSource db) { return new Service(db); }
        @Bean AnnotatedService annotatedService(DataSource db) { return new AnnotatedService(db); }
        @Bean Outer outer(Service service) { return new Outer(service); }
    }

    static class Service {
        private final JdbcTemplate jdbc;

        Service(DataSource db) { jdbc = new JdbcTemplate(db); }

        public String url() {
            return jdbc.execute((ConnectionCallback<String>) connection -> connection.getMetaData().getURL());
        }

        @ReadDataSource public String readDefault() { return url(); }
        @WriteDataSource public String writeDefault() { return url(); }
        @ReadDataSource(cluster = "other") public String readOther() { return url(); }
        @WriteDataSource(cluster = "other") public String writeOther() { return url(); }
        @ReadDataSource(cluster = "unknown") public String unknown() { return url(); }
        @ReadDataSource(cluster = "disabled") public String disabled() { return url(); }
        @ReadDataSource(cluster = "invalid") public String invalid() { return url(); }
        @ReadDataSource(cluster = "fallback") public String fallback() { return url(); }
        @ReadDataSource(cluster = "other") public void failing() { throw new IllegalStateException("业务异常"); }
        @ReadDataSource(cluster = "other") public List<String> withHelper() {
            return List.of(url(), DataSourceContextHolder.executeWrite(this::url), url());
        }

        @Transactional
        public String plainWrite() { return insert(8); }

        @Transactional(propagation = Propagation.SUPPORTS)
        @ReadDataSource(cluster = "other")
        public String supportsRead() { return url(); }

        @Transactional
        @ReadDataSource(cluster = "other", force = true)
        public String forcedWrite() { return insert(1); }

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @ReadDataSource
        public String suspendedRead() { return url(); }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @WriteDataSource
        public String independent() { return insert(2); }

        public String insert(int id) {
            jdbc.update("insert into events values (?)", id);
            return url();
        }
    }

    @WriteDataSource(cluster = "other", priority = 2)
    static class AnnotatedService {
        private final Service service;

        AnnotatedService(DataSource db) { service = new Service(db); }

        @ReadDataSource(priority = 1) public String classWins() { return service.url(); }
        @ReadDataSource(priority = 2) public String methodWins() { return service.url(); }
        @ReadDataSource @WriteDataSource public String conflict() { return service.url(); }
    }

    static class Outer {
        private final Service service;

        Outer(Service service) { this.service = service; }

        @ReadDataSource(cluster = "other")
        public String startWriteWithinReadRoute() { return service.plainWrite(); }

        @Transactional(readOnly = true)
        @ReadDataSource(cluster = "other")
        public String joinWriteFromReplica() { return service.plainWrite(); }

        @Transactional(readOnly = true)
        @ReadDataSource(cluster = "other")
        public String readOnly() {
            assertThatThrownBy(service::writeOther).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> DataSourceContextHolder.executeWrite(service::url))
                    .isInstanceOf(IllegalStateException.class);
            return service.readOther();
        }

        @Transactional
        @WriteDataSource(cluster = "other")
        public List<String> write() {
            assertThatThrownBy(service::readDefault).isInstanceOf(IllegalStateException.class);
            assertThat(service.suspendedRead()).isEqualTo("jdbc:h2:mem:defaultreader");
            return List.of(service.readOther(), service.independent(), service.insert(3));
        }
    }
}
