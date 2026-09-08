package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.internal.RuntimeArtifacts;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.recovery.DefaultAgentRunRecovery;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/**
 * 真实进程级中断：子 JVM 被 SIGKILL 后，父进程只凭磁盘上的已提交快照与账本完成恢复。
 * 恢复路径不含模型网关与工具源，证据是账本无新记录、策略解析只收到原版本、快照除终态外全部保持原值。
 */
class ProcessInterruptionRecoveryTest {
    @Test void aForciblyKilledRunIsFinalizedFromItsCommittedRoundWithoutAnyModelOrToolCall() throws Exception {
        Path dir = Files.createTempDirectory("nebula-agent-interruption");
        Path log = dir.resolve("child.log");
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var child = new ProcessBuilder(java, "-cp", classpath(), InterruptedRunMain.class.getName(), dir.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            awaitMarker(dir, child, log);
            assertThat(child.isAlive()).as("child must still be blocked inside the second model dispatch").isTrue();
        } finally {
            child.destroyForcibly();
        }
        assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(child.exitValue()).as("forcibly killed, never a normal exit").isNotZero();

        var clock = new AtomicReference<>(Instant.now().toString());
        var store = new FileRunStore(dir, clock::get);
        var ledgerBefore = FileAttemptLedger.read(dir);
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            var interrupted = store.load("run", f.context).orElseThrow();
            assertThat(interrupted.status()).isEqualTo("RUNNING");
            assertThat(interrupted.revision()).isEqualTo(1);
            assertThat(interrupted.artifacts()).anyMatch(a -> a.type().equals("RESULT")).anyMatch(RuntimeArtifacts::reserved);
            assertThat(interrupted.budget().counters().remote()).isEqualTo(1);
            assertThat(interrupted.budget().counters().models()).isEqualTo(1);
            assertThat(store.read().orElseThrow().event()).isNull();
            assertThat(ledgerBefore).extracting(FileAttemptLedger.Entry::kind).containsExactly("OPENED", "SETTLED", "OPENED");
            var open = ledgerBefore.get(2);
            assertThat(ledgerBefore).noneMatch(e -> e.kind().equals("SETTLED") && e.attemptId().equals(open.attemptId()));
            assertThat(open.tokens()).as("crash window cost stays at the reserved upper bound").isEqualTo(1000);

            // 同一消息再次到达：活跃运行不被接管续跑，也不启动第二个 SDK 循环。
            f.storeOverride = store; SpringAiAgentRuntimeTest.happy(f);
            assertThatThrownBy(f::execute).isInstanceOf(AgentStorageException.class).hasMessage("RUN_ALREADY_ACTIVE");
            assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero(); assertThat(store.commits).isZero();

            var resolutions = new ArrayList<TaskPolicyVersion>();
            var events = new ArrayList<AgentEvent>();
            var recovery = new DefaultAgentRunRecovery(store, version -> {
                resolutions.add(version);
                return Optional.of(view -> new RecoveryDecision("PARTIAL", "RUN_EXPIRED"));
            }, f.sources, events::add, (event, delivery) -> { }, Duration.ofSeconds(1));

            // 租约与截止期都未到：NOOP；只有截止期到而租约未到：仍 NOOP；两者都到：按原版本收尾。
            assertThat(recovery.markExpired("run", 1, f.context).outcome()).isEqualTo(RecoveryResult.Outcome.NOOP);
            clock.set(interrupted.runDeadline());
            assertThat(Instant.parse(interrupted.leaseUntil())).isAfter(Instant.parse(interrupted.runDeadline()));
            assertThat(recovery.markExpired("run", 1, f.context).outcome()).isEqualTo(RecoveryResult.Outcome.NOOP);
            assertThat(store.recoveryCommits).isZero(); assertThat(resolutions).isEmpty();

            clock.set(interrupted.leaseUntil());
            var result = recovery.markExpired("run", 1, f.context);
            assertThat(result.outcome()).isEqualTo(RecoveryResult.Outcome.FINALIZED);
            var committed = result.committed();
            assertThat(committed.status()).isEqualTo("PARTIAL"); assertThat(committed.reasonCode()).isEqualTo("RUN_EXPIRED");
            assertThat(committed.revision()).isEqualTo(2);
            assertThat(committed.policy()).isEqualTo(interrupted.policy());
            assertThat(committed.request()).isEqualTo(interrupted.request());
            assertThat(committed.catalog()).isEqualTo(interrupted.catalog());
            assertThat(committed.budget()).isEqualTo(interrupted.budget());
            assertThat(committed.state()).isEqualTo(interrupted.state());
            assertThat(committed.artifacts()).isEqualTo(interrupted.artifacts());
            assertThat(committed.entities()).isEqualTo(interrupted.entities());
            assertThat(committed.leaseUntil()).isEqualTo(interrupted.leaseUntil());
            assertThat(committed.runDeadline()).isEqualTo(interrupted.runDeadline());
            assertThat(resolutions).containsExactly(interrupted.policy());
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo(AgentEvent.Kind.SNAPSHOT_COMMITTED);
                assertThat(event.revision()).isEqualTo(2); assertThat(event.status()).isEqualTo("PARTIAL");
            });
            assertThat(store.read().orElseThrow().snapshot()).isEqualTo(committed);
            assertThat(FileAttemptLedger.read(dir)).as("recovery never opens or settles a model attempt").isEqualTo(ledgerBefore);
            assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero();

            // 终态后重复恢复与重复消息都只读：不再提交，也不调用模型。
            assertThat(recovery.markExpired("run", 2, f.context).outcome()).isEqualTo(RecoveryResult.Outcome.NOOP);
            assertThat(store.recoveryCommits).isEqualTo(1);
            var replay = f.execute();
            assertThat(replay.reused()).isTrue(); assertThat(replay.snapshot()).isEqualTo(committed);
            assertThat(f.modelCalls).isZero(); assertThat(f.toolCalls).isZero(); assertThat(store.commits).isZero();
        }
    }

    private static String classpath() {
        for (String key : List.of("surefire.test.class.path", "java.class.path")) {
            String value = System.getProperty(key);
            if (value != null && !value.isBlank()) return value;
        }
        throw new IllegalStateException("NO_CLASSPATH");
    }

    private static void awaitMarker(Path dir, Process child, Path log) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (!Files.exists(dir.resolve(InterruptedRunMain.MARKER))) {
            if (!child.isAlive()) fail("child exited before blocking, exit=" + child.exitValue() + "\n" + Files.readString(log));
            if (System.nanoTime() > deadline) { child.destroyForcibly(); fail("child never reached the blocked marker\n" + Files.readString(log)); }
            Thread.sleep(50);
        }
    }
}
