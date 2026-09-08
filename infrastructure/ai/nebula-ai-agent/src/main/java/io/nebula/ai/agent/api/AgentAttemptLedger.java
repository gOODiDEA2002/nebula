package io.nebula.ai.agent.api;

import io.nebula.ai.agent.budget.ExecutionBudget;
import java.time.Instant;
import java.util.Objects;

/**
 * 模型尝试账本端口（NB-D04）：在崩溃窗口内保住每次已发送模型尝试的成本上界。
 * <p>
 * 协议：{@link #opened} 必须在返回前持久化，失败时执行器抛出 {@code ATTEMPT_LEDGER_UNAVAILABLE} 且不会发送请求；
 * {@link #settled} 尽力而为，失败不影响运行结果。一条只有 opened 没有 settled 的记录，代表进程在收据到达前崩溃，
 * 其成本按 {@link Attempt#tokenUpperBound()} 保守计量，绝不按零计。
 * 记录中只有运行、执行与档案标识，不得带入用户令牌或提示词内容。
 */
public interface AgentAttemptLedger {
    record Attempt(String runId, String executionId, String attemptId, String profileId, String model,
                   ExecutionBudget.Purpose purpose, long tokenUpperBound, Instant openedAt) {
        public Attempt {
            Objects.requireNonNull(runId); Objects.requireNonNull(executionId); Objects.requireNonNull(attemptId);
            Objects.requireNonNull(profileId); Objects.requireNonNull(model); Objects.requireNonNull(purpose);
            Objects.requireNonNull(openedAt);
            if (tokenUpperBound < 1) throw new IllegalArgumentException("INVALID_ATTEMPT");
        }
    }

    /** 发送前登记；返回即视为已持久化。抛出任何异常都会阻止本次发送。 */
    void opened(Attempt attempt);

    /** 结清（含未发送 NOT_DISPATCHED 与无收据 UNKNOWN）；抛出的运行时异常由执行器吞掉并计数。 */
    void settled(Attempt attempt, ExecutionBudget.Settlement settlement, Instant settledAt);
}
