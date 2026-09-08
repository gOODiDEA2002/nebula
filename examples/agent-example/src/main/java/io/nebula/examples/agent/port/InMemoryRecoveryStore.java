package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentRecoveryStore;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.RecoveryDecision;
import io.nebula.ai.agent.model.RecoveryView;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 端口五：AgentRecoveryStore —— 应用负责「进程崩了以后，谁来给这次运行盖终态章」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>{@code loadForRecovery} 返回的 {@code observedAt} 必须是**存储侧时间**（真实实现用数据库时间），
 *       不能用发起恢复那台机器的本地时钟，否则时钟漂移会让未过期的运行被判过期。</li>
 *   <li>{@code commitExpired} 必须是条件写：只有当库里版本仍等于 {@code expected.snapshot().revision()}
 *       且状态仍是活跃态时才允许落库，快照与事件同一事务提交。框架随后会重新读回并逐字节比对指纹，
 *       写歪了会得到 {@code RECOVERY_COMMIT_UNCONFIRMED} 而不是一个假成功。</li>
 *   <li>终态快照必须由存储按 {@code decision} 派生：版本 +1、状态取 decision、事件序号回到该版本的块首，
 *       其余字段（请求、策略、目录、预算、阶段、状态、制品、实体、租约、总截止）全部原样保留。
 *       恢复只允许「保留已有成果或明确失败」，不允许借恢复刷新证据。</li>
 *   <li>{@code committedEvent} 必须返回刚刚同事务写入的那条事件本身。</li>
 * </ul>
 * 本示例与 {@link InMemoryRunStore} 共用同一份进程内数据，对应真实系统里两个端口读写同一张运行表。
 */
public final class InMemoryRecoveryStore implements AgentRecoveryStore {

    private final InMemoryRunStore runs;
    private final Supplier<Instant> storageClock;

    /**
     * @param runs         与运行存储共用的同一份数据
     * @param storageClock 存储侧观察时间；示例里可由测试推进，真实实现取数据库当前时间
     */
    public InMemoryRecoveryStore(InMemoryRunStore runs, Supplier<Instant> storageClock) {
        this.runs = Objects.requireNonNull(runs);
        this.storageClock = Objects.requireNonNull(storageClock);
    }

    @Override
    public RecoveryView loadForRecovery(String runId, AgentExecutionContext context) {
        return new RecoveryView("1.0", runs.entry(runId).snapshot(), storageClock.get().toString());
    }

    @Override
    public synchronized boolean commitExpired(RecoveryView expected, RecoveryDecision decision, AgentEvent event,
                                              AgentExecutionContext context) {
        String runId = expected.snapshot().runId();
        AgentRunSnapshot current = runs.entry(runId).snapshot();
        if (current.revision() != expected.snapshot().revision() || !expected.active()) {
            return false;
        }
        runs.replace(runId, terminal(current, decision), event);
        return true;
    }

    @Override
    public AgentEvent committedEvent(String runId, AgentExecutionContext context) {
        return runs.entry(runId).committedEvent();
    }

    /** 与框架侧的期望终态逐字段一致；差一个字段就会在指纹比对时被拒。 */
    private static AgentRunSnapshot terminal(AgentRunSnapshot before, RecoveryDecision decision) {
        long revision = Math.addExact(before.revision(), 1);
        return new AgentRunSnapshot(before.schemaVersion(), before.runId(), revision, decision.status(), before.request(),
                before.policy(), before.catalog(), before.budget(), before.phase(), before.state(), before.artifacts(),
                before.entities(), before.leaseUntil(), before.runDeadline(),
                revision * EventPosition.SEQUENCE_BLOCK, decision.reasonCode());
    }
}
