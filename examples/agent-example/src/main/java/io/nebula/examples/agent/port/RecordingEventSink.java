package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentEventSink;
import io.nebula.ai.agent.event.AgentEvent;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 端口七：AgentEventSink —— 应用负责「把运行进展推给谁」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>只做投递。事件发送失败**不能**回滚已经提交的业务状态，也不能触发工具重跑；
 *       已确认的终态永远可以从 {@code AgentRunStore} 再读一次。</li>
 *   <li>消费侧按 {@code (revision, sequence)} 去重与排序：{@code SNAPSHOT_COMMITTED} 代表
 *       「去读这个版本的快照」，{@code HINT} 只是过程提示，不能拿提示事件拼业务结论。</li>
 *   <li>投递线程没有业务状态写权限，不要在这里改运行状态。</li>
 * </ul>
 * 本示例把事件记进内存列表，测试用它断言事件序列。示例同时演示了消费侧游标
 * {@code RunEventChannel.Cursor} 的用法（见 AgentExampleRunTest）。
 */
public final class RecordingEventSink implements AgentEventSink {

    private final List<AgentEvent> events = new CopyOnWriteArrayList<>();

    @Override
    public void accept(AgentEvent event) {
        events.add(event);
    }

    public List<AgentEvent> events() {
        return List.copyOf(events);
    }
}
