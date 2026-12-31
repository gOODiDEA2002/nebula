package io.nebula.data.persistence.config;

/** 每次填充时解析实际操作者。无身份时返回 null，系统任务由业务显式提供服务账号。 */
@FunctionalInterface
public interface AuditUserProvider {
    Long currentUserId();
}
