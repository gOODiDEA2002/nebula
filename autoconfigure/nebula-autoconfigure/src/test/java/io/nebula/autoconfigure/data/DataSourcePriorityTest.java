package io.nebula.autoconfigure.data;

import com.zaxxer.hikari.HikariDataSource;
import io.nebula.data.persistence.datasource.DataSourceManager;
import io.nebula.data.persistence.readwrite.DynamicDataSource;
import io.nebula.data.persistence.readwrite.ReadWriteDataSourceManager;
import org.apache.shardingsphere.driver.jdbc.core.datasource.ShardingSphereDataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证分片、读写分离和普通数据源的优先级。 */
class DataSourcePriorityTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataPersistenceAutoConfiguration.class,
                    ReadWriteDataSourceAutoConfiguration.class, ShardingSphereAutoConfiguration.class,
                    DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class))
            .withPropertyValues("nebula.data.persistence.enabled=true",
                    "nebula.data.persistence.mapper-packages=probe.nothing");

    @BeforeAll
    static void checkAutoConfigurationRegistration() {
        // 显式加载配置类时也要检查应用能否通过自动配置入口发现它们。
        assertThat(ImportCandidates.load(AutoConfiguration.class, DataSourcePriorityTest.class.getClassLoader()))
                .contains(DataPersistenceAutoConfiguration.class.getName(),
                        ReadWriteDataSourceAutoConfiguration.class.getName(),
                        ShardingSphereAutoConfiguration.class.getName());
    }

    @Test
    void shouldUseNormalDataSource() {
        withSources(runner, "primary").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DataSource.class);
            var manager = context.getBean(DataSourceManager.class);
            assertThat(context.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class)
                    .isSameAs(manager.getPrimaryDataSource());
        });
    }

    @Test
    void shouldUseDynamicDataSource() {
        readWrite("default", true).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DataSource.class);
            assertThat(context.getBean(DataSource.class)).isInstanceOf(DynamicDataSource.class);
        });
    }

    @Test
    void shouldUseShardingDataSource() {
        withSharding(runner.withPropertyValues("nebula.data.persistence.primary=ds0")).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DataSource.class);
            assertThat(context.getBean(DataSource.class)).isInstanceOf(ShardingSphereDataSource.class);
        });
    }

    @Test
    void primaryDataSourceShouldBeSharding() {
        withSharding(readWrite("product-cluster", false)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DataSource.class);
            assertThat(context.getBean(DataSource.class)).isInstanceOf(ShardingSphereDataSource.class);
        });
    }

    @Test
    void shardingWinsEvenWhenDynamicRoutingIsEnabled() {
        withSharding(readWrite("default", true)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DataSource.class)
                    .hasSingleBean(ReadWriteDataSourceManager.class);
            assertThat(context.getBean(DataSource.class)).isInstanceOf(ShardingSphereDataSource.class);
        });
    }

    @Test
    void shouldHaveReadWriteDataSourceManager() {
        withSharding(readWrite("product-cluster", false)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ReadWriteDataSourceManager.class);
            var sources = context.getBean(DataSourceManager.class);
            var routes = context.getBean(ReadWriteDataSourceManager.class);
            assertThat(routes.getWriteDataSource("product-cluster")).isSameAs(sources.getDataSource("master"));
            assertThat(routes.getReadDataSource("product-cluster")).isSameAs(sources.getDataSource("slave01"));
        });
    }

    @Test
    void shouldHaveDataSourceManager() {
        withSharding(readWrite("product-cluster", false)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DataSourceManager.class);
            assertThat(context.getBean(DataSourceManager.class).getDataSourceNames())
                    .containsExactlyInAnyOrder("primary", "master", "slave01", "ds0", "ds1");
        });
    }

    private ApplicationContextRunner withSources(ApplicationContextRunner context, String... names) {
        for (String name : names) {
            String prefix = "nebula.data.persistence.sources." + name;
            context = context.withPropertyValues(prefix + ".driver-class-name=org.h2.Driver",
                    prefix + ".url=jdbc:h2:mem:priority_" + name + ";MODE=MySQL", prefix + ".username=sa");
        }
        return context;
    }

    private ApplicationContextRunner readWrite(String cluster, boolean dynamicRouting) {
        String prefix = "nebula.data.read-write-separation.clusters." + cluster;
        return withSources(runner, "primary", "master", "slave01").withPropertyValues(
                "nebula.data.read-write-separation.enabled=true",
                "nebula.data.read-write-separation.dynamic-routing=" + dynamicRouting,
                "nebula.data.read-write-separation.aspect-enabled=true",
                prefix + ".enabled=true", prefix + ".master=master", prefix + ".slaves[0]=slave01");
    }

    private ApplicationContextRunner withSharding(ApplicationContextRunner context) {
        String schema = "nebula.data.sharding.schemas.default.";
        String table = schema + "tables[0].";
        return withSources(context, "ds0", "ds1").withPropertyValues(
                "nebula.data.sharding.enabled=true",
                schema + "data-sources[0]=ds0", schema + "data-sources[1]=ds1",
                table + "logic-table=t_order",
                table + "actual-data-nodes=ds$->{0..1}.t_order_$->{0..1}",
                table + "database-sharding-config.sharding-column=user_id",
                table + "database-sharding-config.algorithm-name=db-mod",
                table + "database-sharding-config.algorithm-expression=ds$->{user_id % 2}",
                table + "table-sharding-config.sharding-column=id",
                table + "table-sharding-config.algorithm-name=table-mod",
                table + "table-sharding-config.algorithm-expression=t_order_$->{id % 2}",
                table + "key-generate-config.column=id",
                table + "key-generate-config.algorithm-name=snowflake");
    }
}
