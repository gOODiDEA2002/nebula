package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;

/** 显式受控写来源；普通 invoke 永远不能派发写操作。 */
public interface ControlledWriteToolSource extends AgentToolSource {
    /**
     * 将效果查找、PREPARED 保存、来源派发和 APPLIED 保存包在来源的稳定租约内。
     * 本地文件来源用它持有跨进程工作区锁；默认实现只为没有额外并发资源的来源保留兼容。
     */
    default <T> T withEffectLease(EffectAction<T> action) throws Exception { return action.run(); }

    ToolEffectPreparation prepareEffect(ToolInvocation invocation, AgentExecutionContext context) throws Exception;

    ToolExecutionOutcome invokePrepared(ToolInvocation invocation, ToolEffectRecord prepared,
                                        ToolEffectOwnerKey owner, ToolEffectStore store,
                                        AgentExecutionContext context) throws Exception;

    ToolExecutionOutcome inspectEffect(ToolInvocation invocation, String operationId, ToolEffectOwnerKey owner,
                                       ToolEffectStore store, AgentExecutionContext context) throws Exception;

    @Override
    default AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) {
        throw new IllegalStateException("CONTROLLED_WRITE_REQUIRES_PREPARED");
    }

    @FunctionalInterface
    interface EffectAction<T> { T run() throws Exception; }
}
