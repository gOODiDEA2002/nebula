package io.nebula.data.persistence.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.injector.AbstractMethod;
import com.baomidou.mybatisplus.core.injector.ISqlInjector;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.ReflectionKit;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlSource;

import java.util.Map;
import java.util.Set;

/**
 * 保留原注入器的默认或业务方法，只为 Nebula Mapper 追加物理删除。
 */
public final class PhysicalDeleteSqlInjector implements ISqlInjector {

    private final ISqlInjector delegate;

    private PhysicalDeleteSqlInjector(ISqlInjector delegate) {
        this.delegate = delegate;
    }

    public static void configure(GlobalConfig config, ISqlInjector custom) {
        config.setSqlInjector(new PhysicalDeleteSqlInjector(custom == null ? config.getSqlInjector() : custom));
    }

    @Override
    public void inspectInject(MapperBuilderAssistant assistant, Class<?> mapper) {
        delegate.inspectInject(assistant, mapper);
        if (!BaseMapper.class.isAssignableFrom(mapper)) {
            return;
        }
        Class<?> model = ReflectionKit.getSuperClassGenericType(mapper, BaseMapper.class, 0);
        if (model == null) {
            return;
        }
        TableInfo table = TableInfoHelper.initTableInfo(assistant, model);
        if (table.havePK()) {
            new DeleteById().inject(assistant, mapper, model, table);
        }
        new DeleteByCondition().inject(assistant, mapper, model, table);
    }

    private static final class DeleteById extends AbstractMethod {
        DeleteById() {
            super("deleteByIdPhysical");
        }

        @Override
        public MappedStatement injectMappedStatement(Class<?> mapper, Class<?> model, TableInfo table) {
            String sql = "DELETE FROM " + table.getTableName() + " WHERE " + table.getKeyColumn() + " = #{id}";
            SqlSource source = createSqlSource(configuration, sql, Map.class);
            return addDeleteMappedStatement(mapper, params -> {
                Object id = ((Map<?, ?>) params).get("id");
                if (id == null || id instanceof CharSequence text && text.toString().isBlank()) {
                    throw new IllegalArgumentException("物理删除的主键不能为空");
                }
                return source.getBoundSql(params);
            });
        }
    }

    private static final class DeleteByCondition extends AbstractMethod {
        private static final Set<Class<?>> SUPPORTED = Set.of(QueryWrapper.class, LambdaQueryWrapper.class,
                UpdateWrapper.class, LambdaUpdateWrapper.class);

        DeleteByCondition() {
            super("deletePhysical");
        }

        @Override
        public MappedStatement injectMappedStatement(Class<?> mapper, Class<?> model, TableInfo table) {
            // 包含实体主键与显式逻辑删除字段，避免注入默认的“未删除”过滤条件。
            String entity = table.getAllSqlWhere(true, false, true, "ew.entity.");
            String script = """
                    <script>
                    DELETE FROM %s WHERE
                    <trim prefixOverrides="AND |OR ">
                      <if test="ew.entity != null">%s</if>
                      <if test="ew.nonEmptyOfNormal">AND ${ew.sqlSegment}</if>
                    </trim>
                    <if test="ew.emptyOfNormal">${ew.sqlSegment}</if>
                    </script>
                    """.formatted(table.getTableName(), entity);
            SqlSource source = createSqlSource(configuration, script, Map.class);
            return addDeleteMappedStatement(mapper, params -> {
                Wrapper<?> wrapper = (Wrapper<?>) ((Map<?, ?>) params).get("ew");
                if (wrapper == null) {
                    throw new IllegalArgumentException("物理删除条件不能为空");
                }
                if (!SUPPORTED.contains(wrapper.getClass()) || wrapper.getSqlSet() != null) {
                    throw new IllegalArgumentException("物理删除不支持该 Wrapper: " + wrapper.getClass().getName());
                }
                if (wrapper.isEmptyOfWhere()) {
                    throw new IllegalArgumentException("物理删除必须指定实体条件或筛选条件");
                }
                return source.getBoundSql(params);
            });
        }
    }
}
