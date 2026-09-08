package io.nebula.ai.spring.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

/**
 * 进程中断测试的子进程入口：用正式 SDK 循环跑完第一轮工具调用并提交 RUNNING 快照，
 * 在第二次模型请求已登记账本、尚未发送时写下标记并永久阻塞，等待父进程强制终止。
 */
final class InterruptedRunMain {
    static final String MARKER = "blocked.marker";

    private InterruptedRunMain() { }

    public static void main(String[] args) {
        var dir = Path.of(args[0]);
        try (var f = new SpringAiAgentRuntimeTest.Fixture()) {
            f.storeOverride = new FileRunStore(dir, () -> Instant.now().toString());
            f.ledgerOverride = new FileAttemptLedger(dir);
            f.modelTimeout = Duration.ofMinutes(30);
            f.initialArtifacts = List.of(f.artifact("RESULT"));
            SpringAiAgentRuntimeTest.happy(f);
            f.beforeGateway = () -> {
                if (f.modelCalls != 1) return;
                try { Files.writeString(dir.resolve(MARKER), "blocked before second model dispatch"); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
                while (true) LockSupport.park();
            };
            f.execute();
        }
    }
}
