package io.nebula.autoconfigure.data.physical;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.injector.AbstractMethod;
import com.baomidou.mybatisplus.core.injector.DefaultSqlInjector;
import com.baomidou.mybatisplus.core.injector.ISqlInjector;
import com.baomidou.mybatisplus.core.injector.methods.SelectCount;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import io.nebula.autoconfigure.data.DataPersistenceAutoConfiguration;
import io.nebula.data.persistence.config.DefaultMetaObjectHandler;
import io.nebula.data.persistence.mapper.BaseMapper;
import io.nebula.data.persistence.service.impl.ServiceImpl;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.schema.Column;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PhysicalDeleteTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataPersistenceAutoConfiguration.class))
            .withUserConfiguration(Beans.class)
            .withPropertyValues("nebula.data.persistence.enabled=true",
                    "nebula.data.persistence.mapper-packages=io.nebula.autoconfigure.data.physical",
                    "nebula.data.persistence.sources.primary.driver-class-name=org.h2.Driver",
                    "nebula.data.persistence.sources.primary.url=jdbc:h2:mem:physical;MODE=MySQL",
                    "nebula.data.persistence.sources.primary.username=sa");

    @Test
    void deletesLiveAndSoftDeletedRowsAndLeavesNormalRemoveUnchanged() {
        runner.run(context -> {
            var db = prepare(context.getBean(DataSource.class));
            var service = context.getBean(EntryService.class);
            assertThat(service.removeByIdPhysical(1L)).isTrue();
            assertThat(service.removeByIdPhysical(2L)).isTrue();
            assertThat(service.removeByIdPhysical(2L)).isFalse();
            assertThat(service.removePhysical(new LambdaQueryWrapper<Entry>().eq(Entry::getId, 3L))).isTrue();
            assertThat(service.removePhysical(new QueryWrapper<Entry>().eq("entry_key", 8L))).isFalse();
            assertThat(service.removeById(4L)).isTrue();
            assertThat(keys(db)).containsExactly(4L);
            assertThat(db.queryForObject("select deleted from probe_record where entry_key=4", Integer.class)).isOne();
        });
    }

    @Test
    void combinesEntityFieldsLogicalFlagAndWrapperExpressions() {
        runner.run(context -> {
            var db = prepare(context.getBean(DataSource.class));
            var service = context.getBean(EntryService.class);
            var entity = new Entry();
            entity.deleted = 1;
            entity.title = "group";
            assertThat(service.removePhysical(new QueryWrapper<>(entity).in("entry_key", 1, 2, 4))).isTrue();
            assertThat(keys(db)).containsExactly(1L, 3L, 4L);
            var byId = new Entry();
            byId.id = 3L;
            assertThat(service.removePhysical(new QueryWrapper<>(byId))).isTrue();
            assertThat(keys(db)).containsExactly(1L, 4L);
        });
    }

    @Test
    void rejectsInvalidAndUnsupportedConditionsWithoutDeletingAnything() {
        runner.run(context -> {
            var db = prepare(context.getBean(DataSource.class));
            var service = context.getBean(EntryService.class);
            assertThatThrownBy(() -> service.removeByIdPhysical(null)).hasStackTraceContaining("主键");
            assertThatThrownBy(() -> service.removeByIdPhysical("  ")).hasStackTraceContaining("主键");
            assertThatThrownBy(() -> service.removePhysical(null)).hasStackTraceContaining("条件");
            for (Wrapper<Entry> empty : List.of(new QueryWrapper<Entry>(), new QueryWrapper<>(new Entry()),
                    new QueryWrapper<Entry>().eq(false, "entry_key", 1),
                    new QueryWrapper<Entry>().orderByAsc("entry_key"), new QueryWrapper<Entry>().last("LIMIT 1"))) {
                assertThatThrownBy(() -> service.removePhysical(empty)).hasStackTraceContaining("条件");
            }
            var custom = new QueryWrapper<Entry>() { };
            custom.eq("entry_key", 1);
            assertThatThrownBy(() -> service.removePhysical(custom)).hasStackTraceContaining("Wrapper");
            assertThat(keys(db)).containsExactly(1L, 2L, 3L, 4L);
        });
    }

    @Test
    void conditionOnlyUpdateWrappersKeepFiltersAndRejectAssignments() {
        runner.run(context -> {
            var db = prepare(context.getBean(DataSource.class));
            var service = context.getBean(EntryService.class);
            assertThat(service.removePhysical(new UpdateWrapper<Entry>().eq("entry_key", 2))).isTrue();
            assertThat(service.removePhysical(new LambdaUpdateWrapper<Entry>().eq(Entry::getId, 4L))).isTrue();
            assertThatThrownBy(() -> service.removePhysical(new UpdateWrapper<Entry>()
                    .set("title", "changed").eq("entry_key", 1))).hasStackTraceContaining("Wrapper");
            assertThat(keys(db)).containsExactly(1L, 3L);
        });
    }

    @Test
    void honorsTenantPluginCustomInjectorAndRollback() {
        runner.withBean(ISqlInjector.class, CustomInjector::new).run(context -> {
            var db = prepare(context.getBean(DataSource.class));
            context.getBean(MybatisPlusInterceptor.class)
                    .addInnerInterceptor(new TenantLineInnerInterceptor(() -> new LongValue(1)));
            var service = context.getBean(EntryService.class);
            assertThat(context.getBean(EntryMapper.class).countCustom(null)).isEqualTo(2);
            assertThat(service.removeByIdPhysical(4L)).isFalse();
            var transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            transaction.executeWithoutResult(status -> {
                assertThat(service.removeByIdPhysical(1L)).isTrue();
                assertThat(keys(db)).doesNotContain(1L);
                status.setRollbackOnly();
            });
            assertThat(keys(db)).containsExactly(1L, 2L, 3L, 4L);
            assertThat(service.removePhysical(new QueryWrapper<Entry>().eq("title", "group"))).isTrue();
            assertThat(keys(db)).containsExactly(3L, 4L);
        });
    }

    @Test
    void dataPermissionsApplyToBothMapperStatements() {
        runner.run(context -> {
            var db = prepare(context.getBean(DataSource.class));
            context.getBean(MybatisPlusInterceptor.class).addInnerInterceptor(new DataPermissionInterceptor(
                    (where, id) -> new AndExpression(where, new GreaterThan()
                            .withLeftExpression(new Column("entry_key")).withRightExpression(new LongValue(2)))));
            var mapper = context.getBean(EntryMapper.class);
            assertThat(mapper.deleteByIdPhysical(1L)).isZero();
            assertThat(mapper.deletePhysical(new QueryWrapper<Entry>().eq("title", "group"))).isOne();
            assertThatThrownBy(() -> mapper.deletePhysical(new QueryWrapper<Entry>())).hasStackTraceContaining("条件");
            assertThat(keys(db)).containsExactly(1L, 2L, 3L);
        });
    }

    @Test
    void moduleFactoryAlsoRegistersBothDeleteStatements() {
        runner.run(context -> {
            var source = context.getBean(DataSource.class);
            var db = prepare(source);
            var config = new io.nebula.data.persistence.autoconfigure.DataPersistenceAutoConfiguration();
            var factory = config.sqlSessionFactory(source, new MybatisPlusInterceptor(), new DefaultMetaObjectHandler());
            factory.getConfiguration().addMapper(EntryMapper.class);
            try (var session = factory.openSession(true)) {
                String namespace = EntryMapper.class.getName();
                assertThat(session.delete(namespace + ".deleteByIdPhysical", Map.of("id", 2L))).isOne();
                assertThat(session.delete(namespace + ".deletePhysical",
                        Map.of("ew", new QueryWrapper<Entry>().eq("entry_key", 1L)))).isOne();
            }
            assertThat(keys(db)).containsExactly(3L, 4L);
        });
    }

    private JdbcTemplate prepare(DataSource source) {
        var db = new JdbcTemplate(source);
        db.execute("create table probe_record(entry_key bigint primary key, deleted integer, title varchar(80), tenant_id bigint)");
        db.update("insert into probe_record values (1,0,'group',1),(2,1,'group',1),(3,0,'single',1),(4,0,'group',2)");
        return db;
    }

    private List<Long> keys(JdbcTemplate db) {
        return db.queryForList("select entry_key from probe_record order by entry_key", Long.class);
    }

    @TableName("probe_record")
    public static class Entry {
        @TableId(value = "entry_key", type = IdType.INPUT)
        public Long id;
        @TableLogic
        public Integer deleted;
        public String title;
        public Long tenantId;

        public Long getId() { return id; }
    }

    public interface EntryMapper extends BaseMapper<Entry> {
        long countCustom(@Param("ew") Wrapper<Entry> conditions);
    }

    public static class EntryService extends ServiceImpl<EntryMapper, Entry> {
    }

    static class CustomInjector extends DefaultSqlInjector {
        @Override
        public List<AbstractMethod> getMethodList(Configuration configuration, Class<?> mapperClass, TableInfo tableInfo) {
            var methods = new ArrayList<>(super.getMethodList(configuration, mapperClass, tableInfo));
            methods.add(new SelectCount("countCustom"));
            return methods;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Beans {
        @Bean PlatformTransactionManager manager(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean EntryService entryService() { return new EntryService(); }
    }
}
