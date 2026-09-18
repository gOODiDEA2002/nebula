package io.nebula.ai.agent.model;

import java.time.Instant;
import java.util.Objects;
import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 使用数据库观察时间；完整快照保留已提交预算与全部制品，不借恢复刷新证据。 */
public record RecoveryView(String schemaVersion, AgentRunSnapshot snapshot, String observedAt) {
    public RecoveryView {
        Objects.requireNonNull(snapshot);
        if (!java.util.Set.of("1.0", "2.0").contains(schemaVersion) || !schemaVersion.equals(snapshot.schemaVersion())) {
            throw invalid("RECOVERY_VERSION");
        }
        utc(observedAt);
    }
    public boolean active() { return snapshot.status().equals("CREATED") || snapshot.status().equals("RUNNING"); }
    public boolean expired() {
        var now = Instant.parse(observedAt);
        return !Instant.parse(snapshot.leaseUntil()).isAfter(now) && !Instant.parse(snapshot.runDeadline()).isAfter(now);
    }
}
