package io.nebula.ai.agent.artifact;



import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 按命名空间与类型区分主体；展示名称不是实体身份。 */
public record EntityRef(String namespace, String entityType, String entityId) {
    public EntityRef { ids(namespace, entityType, entityId); }
}
