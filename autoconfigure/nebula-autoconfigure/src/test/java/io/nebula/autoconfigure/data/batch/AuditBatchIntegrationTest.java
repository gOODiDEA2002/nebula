package io.nebula.autoconfigure.data.batch;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import net.sf.jsqlparser.expression.LongValue;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSessionFactory;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import io.nebula.autoconfigure.data.DataPersistenceAutoConfiguration;
import io.nebula.data.persistence.config.AuditUserProvider;
import io.nebula.data.persistence.config.MyBatisPlusConfiguration;
import io.nebula.data.persistence.mapper.BaseMapper;
import io.nebula.data.persistence.service.impl.ServiceImpl;
import io.nebula.security.authentication.Authentication;
import io.nebula.security.authentication.SecurityContext;
import io.nebula.security.authentication.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuditBatchIntegrationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataPersistenceAutoConfiguration.class))
            .withUserConfiguration(Beans.class)
            .withPropertyValues("nebula.data.persistence.enabled=true",
                    "nebula.data.persistence.mapper-packages=io.nebula.autoconfigure.data.batch",
                    "nebula.data.persistence.sources.primary.driver-class-name=org.h2.Driver",
                    "nebula.data.persistence.sources.primary.url=jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL",
                    "nebula.data.persistence.sources.primary.username=sa");

    @AfterEach
    void clear() {
        SecurityContext.clearAuthentication();
    }

    private void login(long id, boolean authenticated) {
        Authentication auth = mock(Authentication.class);
        when(auth.isAuthenticated()).thenReturn(authenticated);
        when(auth.getPrincipal()).thenReturn(new UserPrincipal(id, "actor"));
        SecurityContext.setAuthentication(auth);
    }

    @Test
    void authenticatedIdentityIsResolvedPerOperationAndNeverInvented() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            var service = ctx.getBean(EntryService.class);
            login(41, true);
            service.save(new Entry(1, "one"));
            login(62, true);
            service.updateById(new Entry(1, "updated"));
            assertThat(db.queryForObject("select create_by from audit_batch where id=1", Long.class)).isEqualTo(41);
            assertThat(db.queryForObject("select update_by from audit_batch where id=1", Long.class)).isEqualTo(62);
            login(70, false);
            service.save(new Entry(2, "two"));
            clear();
            service.save(new Entry(3, "three"));
            assertThat(db.queryForObject("select count(*) from audit_batch where create_by is null", Integer.class))
                    .isEqualTo(2);
        });
    }

    @Test
    void explicitValuesTakePrecedence() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            var service = ctx.getBean(EntryService.class);
            login(41, true);
            Entry entry = new Entry(1, "one");
            entry.createBy = 87L;
            service.save(entry);
            entry.updateBy = 91L;
            service.updateById(entry);
            assertThat(db.queryForMap("select create_by, update_by from audit_batch"))
                    .containsEntry("CREATE_BY", 87L).containsEntry("UPDATE_BY", 91L);
        });
    }

    @Test
    void withoutSecurityModuleItDoesNotCreateASystemUser() {
        runner.withClassLoader(new FilteredClassLoader("io.nebula.security")).run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            ctx.getBean(EntryService.class).save(new Entry(1, "one"));
            assertThat(db.queryForObject("select create_by from audit_batch", Long.class)).isNull();
            db.execute("delete from audit_batch");
            db.execute("alter table audit_batch alter column create_by set not null");
            Entry explicit = new Entry(2, "manual");
            explicit.createBy = 73L;
            assertThatThrownBy(() -> ctx.getBean(EntryService.class).saveBatchIgnore(
                    List.of(explicit, new Entry(3, "no actor"))))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(ids(db)).isEmpty();
        });
    }

    @Test
    void businessProviderCanSupplySystemActorOrLeaveItEmpty() {
        var actor = new java.util.concurrent.atomic.AtomicReference<Long>(900L);
        runner.withBean(AuditUserProvider.class, () -> actor::get).run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            var service = ctx.getBean(EntryService.class);
            login(41, true);
            service.save(new Entry(1, "system"));
            actor.set(null);
            service.save(new Entry(2, "unknown"));
            assertThat(db.queryForList("select create_by from audit_batch order by id", Long.class))
                    .containsExactly(900L, null);
        });
    }

    @Test
    void failingProviderAbortsInsertButIsNotNeededForAnExplicitValue() {
        runner.withBean(AuditUserProvider.class, () -> () -> { throw new IllegalStateException("identity failure"); })
                .run(ctx -> {
                    var db = prepare(ctx.getBean(DataSource.class));
                    var service = ctx.getBean(EntryService.class);
                    var explicit = new Entry(1, "manual");
                    explicit.createBy = 12L;
                    service.save(explicit);
                    assertThatThrownBy(() -> service.save(new Entry(2, "fail")))
                            .hasStackTraceContaining("identity failure");
                    assertThat(ids(db)).containsExactly(1L);
                });
    }

    @Test
    void incompatibleAuditColumnIsReportedInsteadOfBeingSilentlySkipped() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            login(41, true);
            assertThatThrownBy(() -> ctx.getBean(WrongActorMapper.class).insert(new WrongActor()))
                    .hasStackTraceContaining("createBy").hasStackTraceContaining("java.lang.String");
            assertThat(ids(db)).isEmpty();
        });
    }

    @Test
    void directAndModuleConfigurationShareTheSameOptionalIdentitySource() {
        login(73, true);
        var standalone = new ApplicationContextRunner().withUserConfiguration(MyBatisPlusConfiguration.class);
        standalone.run(ctx -> assertThat(ctx.getBean(AuditUserProvider.class).currentUserId()).isEqualTo(73));
        standalone.withClassLoader(new FilteredClassLoader("io.nebula.security")).run(ctx -> {
            assertThat(ctx).hasSingleBean(MetaObjectHandler.class);
            assertThat(ctx).doesNotHaveBean(AuditUserProvider.class);
        });
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID(), "sa", "");
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(
                        io.nebula.data.persistence.autoconfigure.DataPersistenceAutoConfiguration.class))
                .withBean(DataSource.class, () -> dataSource)
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withPropertyValues("nebula.data.persistence.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(MetaObjectHandler.class);
                    assertThat(ctx.getBean(AuditUserProvider.class).currentUserId()).isEqualTo(73);
                });
    }

    @Test
    void customHandlerIsPreserved() {
        MetaObjectHandler custom = mock(MetaObjectHandler.class);
        runner.withBean(MetaObjectHandler.class, () -> custom).run(ctx ->
                assertThat(ctx.getBean(MetaObjectHandler.class)).isSameAs(custom));
    }

    @Test
    void callbackFailureRollsBackEarlierBatches() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            var service = ctx.getBean(EntryService.class);
            assertThatThrownBy(() -> service.batchProcess(List.of(new Entry(1, "a"), new Entry(2, "b")), 1,
                    rows -> {
                        Entry entry = rows.iterator().next();
                        if (entry.id == 2) throw new IllegalStateException("stop");
                        return service.save(entry);
                    })).isInstanceOf(IllegalStateException.class);
            assertThat(ids(db)).isEmpty();
        });
    }

    @Test
    void ignoresOnlyDuplicateKeysAndKeepsTheFirstValue() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            var service = ctx.getBean(EntryService.class);
            assertThat(service.saveBatchIgnore(null)).isTrue();
            assertThat(service.saveBatchIgnore(List.of())).isTrue();
            login(41, true);
            service.save(new Entry(3, "original"));
            login(62, true);
            List<Entry> rows = List.of(new Entry(3, "changed"), new Entry(6, "first"),
                    new Entry(6, "second"), new Entry(7, "last"), new Entry(8, "last"));
            assertThat(service.saveBatchIgnore(rows)).isTrue();
            assertThat(service.saveBatchIgnore(rows)).isTrue();
            assertThat(ids(db)).containsExactly(3L, 6L, 7L);
            assertThat(db.queryForList("select code from audit_batch order by id", String.class))
                    .containsExactly("original", "first", "last");
            assertThat(db.queryForList("select create_by from audit_batch order by id", Long.class))
                    .containsExactly(41L, 62L, 62L);
        });
    }

    @Test
    void preservesTenantFilteringGeneratedIdsAndDeletedRows() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            db.execute("alter table audit_batch add column tenant_id bigint not null");
            db.execute("insert into audit_batch (id, code, tenant_id, deleted) values (1, 'deleted', 1, 1), (2, 'other', 2, 0)");
            ctx.getBean(MybatisPlusInterceptor.class)
                    .addInnerInterceptor(new TenantLineInnerInterceptor(() -> new LongValue(1)));
            var service = ctx.getBean(EntryService.class);
            var generated = new Entry(null, "fresh");
            assertThat(service.saveBatchIgnore(List.of(new Entry(1, "restore"), new Entry(2, "overwrite"),
                    new Entry(3, "deleted"), generated))).isTrue();
            assertThat(generated.id).isNotNull();
            assertThat(db.queryForList("select code from audit_batch order by id", String.class))
                    .containsExactly("deleted", "other", "fresh");
            assertThat(service.list()).extracting(row -> row.id).containsExactly(generated.id);
            assertThat(db.queryForObject("select tenant_id from audit_batch where id=?", Long.class, generated.id))
                    .isEqualTo(1);
        });
    }

    @Test
    void nonDuplicateErrorsAndOuterRollbackUndoAllNewRows() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            var service = ctx.getBean(EntryService.class);
            service.save(new Entry(3, "original"));
            for (Entry invalid : List.of(new Entry(7, null), new Entry(8, "x".repeat(17)))) {
                assertThatThrownBy(() -> service.saveBatchIgnore(List.of(new Entry(6, "new"),
                        new Entry(3, "duplicate"), invalid)))
                        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                        .isNotInstanceOf(org.springframework.dao.DuplicateKeyException.class);
                assertThat(ids(db)).containsExactly(3L);
            }
            new TransactionTemplate(ctx.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
                assertThat(service.saveBatchIgnore(List.of(new Entry(6, "new"), new Entry(3, "duplicate"))))
                        .isTrue();
                status.setRollbackOnly();
            });
            assertThat(ids(db)).containsExactly(3L);
        });
    }

    @Test
    void deferredExecutionCannotReportSuccess() {
        runner.run(ctx -> {
            var db = prepare(ctx.getBean(DataSource.class));
            ctx.getBean(SqlSessionFactory.class).getConfiguration().setDefaultExecutorType(ExecutorType.BATCH);
            assertThatThrownBy(() -> ctx.getBean(EntryService.class).saveBatchIgnore(List.of(new Entry(1, "new"))))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(ids(db)).isEmpty();
        });
    }

    private JdbcTemplate prepare(DataSource ds) {
        JdbcTemplate db = new JdbcTemplate(ds);
        db.execute("create table audit_batch(id bigint primary key, code varchar(16) not null unique,"
                + " create_by bigint, update_by bigint, deleted int default 0)");
        return db;
    }

    private List<Long> ids(JdbcTemplate db) {
        return db.queryForList("select id from audit_batch order by id", Long.class);
    }

    @TableName("audit_batch")
    public static class Entry {
        @TableId(type = IdType.ASSIGN_ID)
        public Long id;
        public String code;
        @TableLogic
        public Integer deleted;
        @TableField(fill = FieldFill.INSERT)
        public Long createBy;
        @TableField(fill = FieldFill.UPDATE)
        public Long updateBy;

        public Entry() {}
        Entry(long id, String code) { this(Long.valueOf(id), code); }
        Entry(Long id, String code) { this.id = id; this.code = code; }
    }

    @TableName("audit_batch")
    public static class WrongActor {
        @TableId(type = IdType.INPUT)
        public Long id = 100L;
        public String code = "invalid";
        @TableField(fill = FieldFill.INSERT)
        public String createBy;
    }

    public interface WrongActorMapper extends BaseMapper<WrongActor> {}
    public interface EntryMapper extends BaseMapper<Entry> {}
    public static class EntryService extends ServiceImpl<EntryMapper, Entry> {}

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Beans {
        @Bean PlatformTransactionManager manager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean EntryService entryService() { return new EntryService(); }
    }
}
