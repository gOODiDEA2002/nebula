package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.BeginRunResult;
import io.nebula.ai.agent.model.CommitResult;
import io.nebula.ai.agent.schema.ProtocolCodec;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 端口四：AgentRunStore —— 应用负责「运行状态存在哪里、并发时谁说了算」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>{@code begin} 幂等：同一个 runId 第二次进来必须返回 {@code EXISTING} 和已存在的快照，
 *       不能覆盖，也不能凭空造一份新的。</li>
 *   <li>{@code commit} 必须做乐观并发控制：只有 {@code expectedRevision} 与库里当前版本一致才允许写入，
 *       否则返回 {@code CONFLICT}。缺了这一步，两个执行者会互相覆盖终态。</li>
 *   <li>租约归属校验：只有持有租约的那次执行（{@code context.executionId()}）能继续提交。</li>
 *   <li>快照与事件必须同一事务写入（真实实现用数据库事务，本示例用同一把锁 + 同一次赋值）。</li>
 *   <li>每次读写都要重新校验受信身份，不能信任调用方传进来的 runId。</li>
 * </ul>
 * 本示例用进程内 Map + {@code synchronized}，并且写入前把快照过一遍
 * {@link ProtocolCodec}（write / readSnapshot 往返），以此模拟真实持久化必经的序列化环节：
 * 任何不满足协议不变量的快照在这一步就会失败，而不是等到读回时才炸。
 */
public class InMemoryRunStore implements AgentRunStore {

    /** 一条运行记录：当前快照、租约持有者、恢复提交的事件。 */
    record Entry(AgentRunSnapshot snapshot, String owner, AgentEvent committedEvent) { }

    private final Map<String, Entry> runs = new HashMap<>();

    @Override
    public synchronized BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initialSnapshot,
                                             AgentExecutionContext context) {
        requireIdentity(request.runId(), context);
        Entry existing = runs.get(request.runId());
        if (existing != null) {
            return new BeginRunResult(BeginRunResult.Status.EXISTING, existing.snapshot());
        }
        AgentRunSnapshot stored = roundTrip(initialSnapshot);
        runs.put(request.runId(), new Entry(stored, context.executionId(), null));
        return new BeginRunResult(BeginRunResult.Status.CREATED, stored);
    }

    @Override
    public synchronized CommitResult commit(String runId, long expectedRevision, AgentRunSnapshot snapshot,
                                            AgentExecutionContext context) {
        requireIdentity(runId, context);
        Entry existing = runs.get(runId);
        if (existing == null) {
            return new CommitResult(CommitResult.Status.CONFLICT, null);
        }
        if (!existing.owner().equals(context.executionId())) {
            // 租约已经易主：本次执行无权再写，交给恢复流程收尾。
            return new CommitResult(CommitResult.Status.CONFLICT, existing.snapshot());
        }
        if (existing.snapshot().revision() == snapshot.revision()) {
            return new CommitResult(CommitResult.Status.ALREADY_COMMITTED, existing.snapshot());
        }
        if (existing.snapshot().revision() != expectedRevision) {
            return new CommitResult(CommitResult.Status.CONFLICT, existing.snapshot());
        }
        AgentRunSnapshot stored = roundTrip(snapshot);
        runs.put(runId, new Entry(stored, existing.owner(), existing.committedEvent()));
        return new CommitResult(CommitResult.Status.COMMITTED, stored);
    }

    @Override
    public synchronized Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) {
        requireIdentity(runId, context);
        return Optional.ofNullable(runs.get(runId)).map(Entry::snapshot);
    }

    /** 供 {@link InMemoryRecoveryStore} 共享同一份「数据库」，与真实系统里两个端口读写同一张表一致。 */
    synchronized Entry entry(String runId) {
        Entry existing = runs.get(runId);
        if (existing == null) throw new IllegalStateException("RUN_NOT_FOUND");
        return existing;
    }

    synchronized void replace(String runId, AgentRunSnapshot snapshot, AgentEvent event) {
        Entry existing = entry(runId);
        runs.put(runId, new Entry(roundTrip(snapshot), existing.owner(), event));
    }

    private static void requireIdentity(String runId, AgentExecutionContext context) {
        if (!context.identity().runId().equals(runId)) throw new IllegalArgumentException("RUN_IDENTITY_MISMATCH");
    }

    private static AgentRunSnapshot roundTrip(AgentRunSnapshot snapshot) {
        return ProtocolCodec.readSnapshot(ProtocolCodec.write(snapshot));
    }
}
