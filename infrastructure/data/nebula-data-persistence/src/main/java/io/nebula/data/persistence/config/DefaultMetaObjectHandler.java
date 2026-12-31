package io.nebula.data.persistence.config;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;

/**
 * 默认元数据处理器
 * 自动填充创建时间、更新时间等字段
 */
@Slf4j
public class DefaultMetaObjectHandler implements MetaObjectHandler {
    
    // 常用字段名
    private static final String CREATE_TIME = "createTime";
    private static final String CREATED_AT = "createdAt";
    private static final String UPDATE_TIME = "updateTime";
    private static final String UPDATED_AT = "updatedAt";
    private static final String CREATE_BY = "createBy";
    private static final String UPDATE_BY = "updateBy";
    private static final String VERSION = "version";
    private static final String DELETED = "deleted";
    
    private AuditUserProvider auditUserProvider;

    @Autowired(required = false)
    public void setAuditUserProvider(AuditUserProvider provider) {
        this.auditUserProvider = provider;
    }

    @Override
    public void insertFill(MetaObject metaObject) {
        log.debug("开始插入填充...");
        
        // 填充创建时间
        this.strictInsertFill(metaObject, CREATE_TIME, LocalDateTime.class, LocalDateTime.now());
        this.strictInsertFill(metaObject, CREATED_AT, LocalDateTime.class, LocalDateTime.now());
        
        // 填充更新时间
        this.strictInsertFill(metaObject, UPDATE_TIME, LocalDateTime.class, LocalDateTime.now());
        this.strictInsertFill(metaObject, UPDATED_AT, LocalDateTime.class, LocalDateTime.now());
        
        // 填充创建者（如果有用户上下文的话）
        fillUserIfAbsent(metaObject, CREATE_BY);
        
        // 填充版本号
        this.strictInsertFill(metaObject, VERSION, Integer.class, 1);
        
        // 填充删除标记
        this.strictInsertFill(metaObject, DELETED, Integer.class, 0);
        
        log.debug("插入填充完成");
    }
    
    @Override
    public void updateFill(MetaObject metaObject) {
        log.debug("开始更新填充...");
        
        // 填充更新时间
        this.strictUpdateFill(metaObject, UPDATE_TIME, LocalDateTime.class, LocalDateTime.now());
        this.strictUpdateFill(metaObject, UPDATED_AT, LocalDateTime.class, LocalDateTime.now());
        
        // 填充更新者（如果有用户上下文的话）
        fillUserIfAbsent(metaObject, UPDATE_BY);
        
        log.debug("更新填充完成");
    }

    private void fillUserIfAbsent(MetaObject entity, String field) {
        if (auditUserProvider == null || !entity.hasSetter(field) || entity.getValue(field) != null) {
            return;
        }
        Long userId = auditUserProvider.currentUserId();
        if (userId == null) {
            return;
        }
        Class<?> type = entity.getSetterType(field);
        if (type != long.class && !type.isInstance(userId)) {
            throw new IllegalArgumentException("审计字段 " + field + " 无法接收 Long 类型用户 ID: " + type.getName());
        }
        entity.setValue(field, userId);
    }
}
