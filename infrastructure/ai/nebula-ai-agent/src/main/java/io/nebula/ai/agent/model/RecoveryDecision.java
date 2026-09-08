package io.nebula.ai.agent.model;

import java.util.Set;
import static io.nebula.ai.agent.internal.ProtocolValues.id;

/** 恢复只能保留为部分成果或明确失败，不能宣称未完成的运行已全部完成。 */
public record RecoveryDecision(String status, String reasonCode) {
    public RecoveryDecision {
        if (!Set.of("PARTIAL", "FAILED").contains(status)) throw new IllegalArgumentException("RECOVERY_TERMINAL_REQUIRED");
        id(reasonCode);
    }
}
