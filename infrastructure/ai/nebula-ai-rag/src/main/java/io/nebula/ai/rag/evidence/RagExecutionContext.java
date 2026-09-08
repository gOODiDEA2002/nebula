package io.nebula.ai.rag.evidence;

import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/** 调用级受信上下文；不保存凭证，不引用 Agent 状态或建立新的预算。 */
public record RagExecutionContext(long deadlineNanos, LongSupplier nanoClock, RagCancellation cancellation,
                                  RagCallScope resources, List<RagScope.Constraint> requiredScope,
                                  Runnable remoteAttempt, RagResultLimits limits) {
    public RagExecutionContext {
        Objects.requireNonNull(nanoClock);
        Objects.requireNonNull(cancellation);
        Objects.requireNonNull(resources);
        Objects.requireNonNull(remoteAttempt);
        Objects.requireNonNull(limits);
        requiredScope = List.copyOf(requiredScope);
        if (requiredScope.isEmpty() || requiredScope.size() > 32) {
            throw new IllegalArgumentException("INVALID_REQUIRED_SCOPE");
        }
    }
}
