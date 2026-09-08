package io.nebula.examples.agent;

import io.nebula.ai.agent.api.AgentRunRecovery;
import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.api.AgentRuntime;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.AgentStorageException;
import io.nebula.ai.agent.model.BeginRunResult;
import io.nebula.ai.agent.model.CommitResult;
import io.nebula.ai.agent.model.RecoveryResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 状态提交与恢复：提交阶段发生冲突时运行不会伪造完成，随后由恢复流程确定性地盖终态章。
 *
 * <p>这里用一个只拒绝 commit 的存储装饰器模拟「执行进程在提交前失去租约或崩溃」。</p>
 */
class AgentExampleRecoveryTest {

    private final ExampleFixture fixture = new ExampleFixture();

    /** 只在 commit 上返回冲突，其余行为透传，模拟租约易主。 */
    private record ConflictOnCommitStore(AgentRunStore delegate) implements AgentRunStore {
        @Override public BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initialSnapshot, AgentExecutionContext context) {
            return delegate.begin(request, initialSnapshot, context);
        }
        @Override public CommitResult commit(String runId, long expectedRevision, AgentRunSnapshot snapshot, AgentExecutionContext context) {
            return new CommitResult(CommitResult.Status.CONFLICT, null);
        }
        @Override public Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context) {
            return delegate.load(runId, context);
        }
    }

    @Test
    @DisplayName("提交冲突不返回成功；过期后恢复流程提交 FAILED 终态并发出已提交事件")
    void commitConflictLeavesRunForRecovery() {
        String runId = "run-recovery-1";
        var request = ExampleFixture.request(runId, "handbook", "handbook/leave-policy");

        fixture.runner(new ConflictOnCommitStore(fixture.store)).run(application -> {
            var runtime = application.getBean(AgentRuntime.class);
            try (var context = fixture.context(runId)) {
                assertThatThrownBy(() -> runtime.execute(request, context))
                        .isInstanceOf(AgentStorageException.class);
            }

            // 提交失败：库里仍是初始的 CREATED 版本，绝不会被写成完成。
            var stored = fixture.store.load(runId, fixture.context(runId)).orElseThrow();
            assertThat(stored.status()).isEqualTo("CREATED");
            assertThat(stored.revision()).isZero();

            // 存储侧时间推进到租约与总截止之后，这次运行才算过期。
            fixture.storageOffsetMillis.set(Duration.ofMinutes(20).toMillis());

            var recovery = application.getBean(AgentRunRecovery.class);
            RecoveryResult result;
            try (var context = fixture.context(runId)) {
                result = recovery.markExpired(runId, 0, context);
            }

            assertThat(result.outcome()).isEqualTo(RecoveryResult.Outcome.FINALIZED);
            assertThat(result.committed().status()).isEqualTo("FAILED");
            assertThat(result.committed().reasonCode()).isEqualTo("RUN_ABANDONED");
            assertThat(result.committed().revision()).isEqualTo(1);

            var committed = fixture.events.events().stream()
                    .filter(event -> event.type() == AgentEvent.Kind.SNAPSHOT_COMMITTED).toList();
            assertThat(committed.getLast().status()).isEqualTo("FAILED");
            assertThat(committed.getLast().revision()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("未过期的运行不会被恢复流程动手：返回 NOOP")
    void activeRunIsNotFinalizedByRecovery() {
        String runId = "run-recovery-2";
        var request = ExampleFixture.request(runId, "handbook", "handbook/leave-policy");

        fixture.runner(new ConflictOnCommitStore(fixture.store)).run(application -> {
            var runtime = application.getBean(AgentRuntime.class);
            try (var context = fixture.context(runId)) {
                assertThatThrownBy(() -> runtime.execute(request, context)).isInstanceOf(AgentStorageException.class);
            }
            var recovery = application.getBean(AgentRunRecovery.class);
            try (var context = fixture.context(runId)) {
                // 存储侧时间没有推进，租约仍然有效。
                assertThat(recovery.markExpired(runId, 0, context).outcome()).isEqualTo(RecoveryResult.Outcome.NOOP);
            }
        });
    }
}
