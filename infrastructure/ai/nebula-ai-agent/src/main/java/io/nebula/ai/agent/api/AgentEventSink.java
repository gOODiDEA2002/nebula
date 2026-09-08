package io.nebula.ai.agent.api;

import io.nebula.ai.agent.event.AgentEvent;

/** 应用事件接收端口；发送失败不能回滚业务提交或重跑工具。 */
@FunctionalInterface
public interface AgentEventSink {
    void accept(AgentEvent event);
}
