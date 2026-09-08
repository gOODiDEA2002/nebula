package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.budget.ExecutionBudget;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 端口八：AgentAttemptLedger —— 应用负责「进程崩在收据回来之前时，这笔钱还算不算」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>{@code opened} 必须在返回之前真正落库（真实实现是一次同步写入）。这里抛异常，
 *       执行器就以 {@code ATTEMPT_LEDGER_UNAVAILABLE} 中止且**不会**发出模型请求；
 *       写成异步或本地缓存，等于把崩溃窗口里的成本敞开。</li>
 *   <li>{@code settled} 是尽力而为：失败不影响运行结果，框架会吞掉并计数。</li>
 *   <li>只有 opened 没有 settled 的记录，代表进程崩在收据到达之前，
 *       事后必须按 {@code tokenUpperBound} 保守计费，绝不能按零计。</li>
 *   <li>账本里只放运行、执行、档案标识，不得写入用户令牌或提示词内容。</li>
 * </ul>
 * 本示例用进程内 Map 记录，并提供 {@link #unsettled()} 展示「崩溃窗口内待保守计费」的那部分。
 */
public final class InMemoryAttemptLedger implements AgentAttemptLedger {

    /** 一条账本记录：尝试本身、结算结果（未结算时为 null）。 */
    public record Entry(Attempt attempt, ExecutionBudget.Settlement settlement) { }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    @Override
    public synchronized void opened(Attempt attempt) {
        // 真实实现在这里同步写库；写失败必须抛异常，让执行器放弃本次发送。
        entries.put(attempt.attemptId(), new Entry(attempt, null));
    }

    @Override
    public synchronized void settled(Attempt attempt, ExecutionBudget.Settlement settlement, Instant settledAt) {
        entries.computeIfPresent(attempt.attemptId(), (id, entry) -> new Entry(entry.attempt(), settlement));
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /** 崩溃窗口内没有结清的尝试；事后必须按 {@code tokenUpperBound} 保守计费。 */
    public synchronized List<Entry> unsettled() {
        return entries.values().stream().filter(entry -> entry.settlement() == null).toList();
    }
}
