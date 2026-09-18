package io.nebula.examples.agent.support;

import io.nebula.ai.agent.tool.*;

import java.time.Clock;
import java.util.List;

/** 在取得同一工作区锁后，只核验未知效果，不恢复模型循环或重放写入。 */
public final class EffectReconciler {
    private EffectReconciler() { }

    public static List<ToolEffectRecord> reconcile(ExampleWorkspace workspace, LocalToolEffectStore store,
                                                   ToolEffectOwnerKey owner, String runId, Clock clock) {
        return workspace.withExclusiveLock(() -> store.findByRunId(owner, runId).stream().map(record -> {
            if (record.state() != ToolEffectState.PREPARED && record.state() != ToolEffectState.UNKNOWN) return record;
            String observed;
            try { observed = workspace.read(record.targetRef()).contentHash(); }
            catch (RuntimeException failure) {
                if (record.state() == ToolEffectState.UNKNOWN) return record;
                return store.compareAndSet(owner, record, record.transition(ToolEffectState.UNKNOWN, null,
                        clock.instant().toString(), "RECONCILE_READ_FAILED"));
            }
            ToolEffectState next;
            if (observed.equals(record.intendedAfterHash())) next = ToolEffectState.APPLIED;
            else if (observed.equals(record.beforeHash())) next = ToolEffectState.NOT_APPLIED;
            else next = ToolEffectState.UNKNOWN;
            if (next == record.state()) return record;
            String stateHash = next == ToolEffectState.APPLIED ? record.intendedAfterHash()
                    : next == ToolEffectState.NOT_APPLIED ? record.beforeHash() : observed;
            return store.compareAndSet(owner, record, record.transition(next, stateHash, clock.instant().toString(), "RECONCILED"));
        }).toList());
    }
}
