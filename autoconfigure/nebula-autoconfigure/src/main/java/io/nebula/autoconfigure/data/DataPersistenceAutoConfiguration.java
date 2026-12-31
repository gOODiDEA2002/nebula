package io.nebula.autoconfigure.data;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import io.nebula.core.common.diagnostic.NebulaComponentSummary;
import io.nebula.core.common.diagnostic.SimpleComponentSummary;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.injector.ISqlInjector;
import io.nebula.data.persistence.mapper.PhysicalDeleteSqlInjector;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import io.nebula.data.persistence.config.DefaultMetaObjectHandler;
import io.nebula.data.persistence.config.MyBatisPlusConfiguration;
import io.nebula.data.persistence.config.MybatisPlusProperties;
import io.nebula.data.persistence.datasource.DataSourceManager;
import io.nebula.data.persistence.transaction.DefaultTransactionManager;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.logging.Log;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * 数据持久层自动配置类
 * 
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
@AutoConfiguration(before = org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class)
@ConditionalOnClass(name = "com.baomidou.mybatisplus.core.mapper.BaseMapper")
@ConditionalOnProperty(prefix = "nebula.data.persistence", name = "enabled", havingValue = "true", matchIfMissing = false)
@EnableConfigurationProperties(MybatisPlusProperties.class)
@Import({
        MyBatisPlusConfiguration.class,
        DataSourceManager.class,
        ReadWriteDataSourceAutoConfiguration.class,
        ShardingSphereAutoConfiguration.class
})
public class DataPersistenceAutoConfiguration {

    /**
     * Mapper 扫描器（替代静态 @MapperScan，使扫描包可配置）。
     * <p>
     * 通过 {@code nebula.data.persistence.mapper-packages}(逗号分隔，默认 io.nebula)配置扫描包，
     * markerInterface 用 MyBatis-Plus 原生 BaseMapper（nebula BaseMapper 亦继承它），
     * 因此标准 MyBatis-Plus 的 Mapper 无需改继承即可被扫描——业务应用只需把该配置指向自己的 mapper 包，
     * 不必再自建 @MapperScan、也不必让 mapper 继承 nebula 的 BaseMapper。
     */
    @Bean
    public static org.mybatis.spring.mapper.MapperScannerConfigurer nebulaMapperScannerConfigurer() {
        org.mybatis.spring.mapper.MapperScannerConfigurer configurer =
                new org.mybatis.spring.mapper.MapperScannerConfigurer();
        configurer.setBasePackage("${nebula.data.persistence.mapper-packages:io.nebula}");
        configurer.setMarkerInterface(com.baomidou.mybatisplus.core.mapper.BaseMapper.class);
        return configurer;
    }

    @Autowired(required = false)
    private DataSourceManager dataSourceManager;

    @Autowired(required = false)
    private ISqlInjector sqlInjector;

    @Autowired(required = false)
    private MybatisPlusProperties mybatisPlusProperties;

    /**
     * 将 DataSourceManager 的主数据源注册为 Spring 的 DataSource Bean (for MyBatis-Plus)
     * 
     * 条件：
     * 1. nebula.data.persistence.enabled = true
     * 2. 没有其他 dataSource Bean（通过类型检查）
     * 3. 分片功能未启用（分片优先级更高）
     * 4. 读写分离动态路由未启用（读写分离优先级更高）
     */
    @Bean("dataSource")
    @Primary
    @ConditionalOnExpression("'${nebula.data.persistence.enabled:false}' == 'true'"
            + " && '${nebula.data.sharding.enabled:false}' != 'true'"
            + " && '${nebula.data.read-write-separation.dynamic-routing:false}' != 'true'")
    @ConditionalOnMissingBean(DataSource.class)
    public DataSource primaryDataSource() {
        // fail-fast: 返回 null 会让下游 sqlSessionFactory 注入报出与根因脱节的错误，
        // 直接抛异常终止启动并给出明确原因。
        if (dataSourceManager == null) {
            throw new IllegalStateException(
                    "nebula.data.persistence.enabled=true 但 DataSourceManager 未初始化，" +
                    "请检查 nebula.data.persistence.datasource.* 数据源配置");
        }
        try {
            DataSource primaryDataSource = dataSourceManager.getPrimaryDataSource();
            log.info("成功使用 Nebula DataSourceManager 的主数据源作为 Spring 的 DataSource Bean（普通数据访问模式）");
            return primaryDataSource;
        } catch (Exception e) {
            throw new IllegalStateException("无法获取 Nebula 主数据源，启动终止：" + e.getMessage(), e);
        }
    }

    /**
     * 为 MyBatis-Plus 配置 SqlSessionFactory
     * 从 nebula.data.persistence.mybatis-plus 读取配置
     */
    @Bean
    @Primary
    @ConditionalOnProperty(prefix = "nebula.data.persistence", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(SqlSessionFactory.class)
    public SqlSessionFactory sqlSessionFactory(
            DataSource dataSource,
            MybatisPlusInterceptor mybatisPlusInterceptor,
            com.baomidou.mybatisplus.core.handlers.MetaObjectHandler metaObjectHandler) throws Exception {
        log.info("配置 MyBatis-Plus SqlSessionFactory，使用 Nebula 数据源");

        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);

        // 获取配置属性（使用默认值如果未配置）
        MybatisPlusProperties props = mybatisPlusProperties != null ? mybatisPlusProperties
                : new MybatisPlusProperties();

        // 配置 MyBatis Configuration
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(props.isMapUnderscoreToCamelCase());

        // 设置日志实现
        String logImplClass = props.getLogImplClass();
        if (StringUtils.hasText(logImplClass)) {
            try {
                @SuppressWarnings("unchecked")
                Class<? extends Log> logClass = (Class<? extends Log>) Class.forName(logImplClass);
                configuration.setLogImpl(logClass);
                log.info("设置 MyBatis 日志实现: {}", logImplClass);
            } catch (ClassNotFoundException e) {
                log.warn("无法加载日志实现类: {}", logImplClass);
            }
        }
        factoryBean.setConfiguration(configuration);

        // 设置 MyBatis-Plus 全局配置
        GlobalConfig globalConfig = new GlobalConfig();
        globalConfig.setMetaObjectHandler(metaObjectHandler);
        PhysicalDeleteSqlInjector.configure(globalConfig, sqlInjector);

        // 设置数据库配置
        GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
        MybatisPlusProperties.DbConfig propsDbConfig = props.getGlobalConfig().getDbConfig();

        // 设置主键类型
        try {
            IdType idType = IdType.valueOf(propsDbConfig.getIdType().toUpperCase());
            dbConfig.setIdType(idType);
        } catch (IllegalArgumentException e) {
            log.warn("无效的主键类型: {}，使用默认值 AUTO", propsDbConfig.getIdType());
            dbConfig.setIdType(IdType.AUTO);
        }

        // 设置逻辑删除配置
        dbConfig.setLogicDeleteField(propsDbConfig.getLogicDeleteField());
        dbConfig.setLogicDeleteValue(String.valueOf(propsDbConfig.getLogicDeleteValue()));
        dbConfig.setLogicNotDeleteValue(String.valueOf(propsDbConfig.getLogicNotDeleteValue()));
        dbConfig.setTableUnderline(propsDbConfig.isTableUnderline());

        globalConfig.setDbConfig(dbConfig);
        factoryBean.setGlobalConfig(globalConfig);

        // 设置插件
        factoryBean.setPlugins(mybatisPlusInterceptor);

        // 设置类型别名包
        String typeAliasesPackage = props.getTypeAliasesPackage();
        if (StringUtils.hasText(typeAliasesPackage)) {
            factoryBean.setTypeAliasesPackage(typeAliasesPackage);
            log.info("设置 MyBatis 类型别名包: {}", typeAliasesPackage);
        }

        // 设置 mapper XML 文件位置
        String mapperLocations = props.getMapperLocations();
        if (StringUtils.hasText(mapperLocations)) {
            PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
            try {
                Resource[] resources = resolver.getResources(mapperLocations);
                if (resources.length > 0) {
                    factoryBean.setMapperLocations(resources);
                    log.info("设置 MyBatis Mapper 位置: {}，找到 {} 个文件", mapperLocations, resources.length);
                }
            } catch (Exception e) {
                log.debug("No mapper XML files found at {}, which is fine for annotation-based mappers",
                        mapperLocations);
            }
        }

        return factoryBean.getObject();
    }

    /**
     * 默认事务管理器
     * 使用 @Qualifier 指定 applicationTaskExecutor，避免与其他 Executor bean 冲突
     */
    @Bean
    @ConditionalOnMissingBean(io.nebula.data.persistence.transaction.TransactionManager.class)
    public DefaultTransactionManager nebulaTransactionManager(
            PlatformTransactionManager platformTransactionManager,
            @Qualifier("applicationTaskExecutor") Executor taskExecutor) {
        log.info("配置Nebula事务管理器");
        return new DefaultTransactionManager(platformTransactionManager, taskExecutor);
    }

    /**
     * 任务执行器（如果没有定义的话）
     */
    @Bean("applicationTaskExecutor")
    @ConditionalOnMissingBean(name = "applicationTaskExecutor")
    public Executor taskExecutor() {
        log.info("配置默认任务执行器");
        return Executors.newFixedThreadPool(10);
    }

    /**
     * 元数据处理器（如果没有定义的话）
     */
    @Bean
    @ConditionalOnMissingBean(com.baomidou.mybatisplus.core.handlers.MetaObjectHandler.class)
    public DefaultMetaObjectHandler defaultMetaObjectHandler() {
        log.info("配置默认元数据处理器");
        return new DefaultMetaObjectHandler();
    }

    /**
     * 组件摘要: 数据持久层
     */
    @Bean
    NebulaComponentSummary persistenceSummary( DataSource primaryDataSource, MybatisPlusProperties mybatisPlusProperties) {
        var details = new java.util.LinkedHashMap<String, String>();
        if (primaryDataSource != null) {
            details.put("DataSource", primaryDataSource.getClass().getName());
            details.put("Driver Class Name", primaryDataSource.getClass().getName());
            // try-with-resources 确保诊断用连接被归还，避免长期泄漏一个池连接
            try (Connection connection = primaryDataSource.getConnection()) {
                DatabaseMetaData metaData = connection.getMetaData();
                details.put("URL", metaData.getURL());
                details.put("Username", metaData.getUserName());
            } catch (Exception e) {
                log.error(e.getMessage());
            }
        }
        if (mybatisPlusProperties != null) {
            details.put("ID Type", mybatisPlusProperties.getGlobalConfig().getDbConfig().getIdType());
            details.put("Logic Delete", mybatisPlusProperties.getGlobalConfig().getDbConfig().getLogicDeleteField());
            details.put("Table Underline",
                    String.valueOf(mybatisPlusProperties.getGlobalConfig().getDbConfig().isTableUnderline()));
            details.put("Mapper Locations", mybatisPlusProperties.getMapperLocations());
            details.put("Log Impl", mybatisPlusProperties.getLogImpl());
        }
        return new SimpleComponentSummary("Data", "Persistence", true, 300, details);
    }
}
