package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.api.AgentRunStore;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class BoundedRunStoreTest {
    private static AgentExecutionContext context(long commitMillis) {
        long started = System.nanoTime();
        return new AgentExecutionContext(new ToolCatalogSnapshot.Identity("run", "app", "svc", "user", "scope", Set.of(), Set.of()),
                new ExecutionBudget(new ExecutionBudget.Limits(2, 1, 1, 1000, 100),
                        new ExecutionBudget.Deadlines(0, 1, commitMillis, 1), () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)),
                new CancellationSignal(), Clock.systemUTC(), "trace");
    }
    private static AgentRunStore store(java.util.concurrent.Callable<Optional<AgentRunSnapshot>> read) {
        return new AgentRunStore() {
            public BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initial, AgentExecutionContext context) { throw new UnsupportedOperationException(); }
            public CommitResult commit(String id, long revision, AgentRunSnapshot value, AgentExecutionContext context) { throw new UnsupportedOperationException(); }
            public Optional<AgentRunSnapshot> load(String id, AgentExecutionContext context) {
                try { return read.call(); }
                catch (RuntimeException failure) { throw failure; }
                catch (Exception failure) { throw new IllegalStateException("READ_FAILED", failure); }
            }
        };
    }

    @Test void storageUsesTheCommitReserveEvenWhenBusinessExecutionWasCancelled() {
        try (var pool = new SourceExecutionPool(1, 2); var context = context(1000)) {
            context.cancellation().cancel();
            assertThat(new BoundedRunStore(store(Optional::empty), pool).load("run", context)).isEmpty();
        }
    }

    @Test void storageTimeoutInterruptsTheAttemptWithoutRetryingIt() throws Exception {
        var calls = new AtomicInteger(); var interrupted = new CountDownLatch(1);
        try (var pool = new SourceExecutionPool(1, 2); var context = context(250)) {
            var bounded = new BoundedRunStore(store(() -> {
                calls.incrementAndGet();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException stopped) { interrupted.countDown(); throw stopped; }
                return Optional.empty();
            }), pool);
            assertThatThrownBy(() -> bounded.load("run", context)).isInstanceOf(IllegalStateException.class);
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).hasValue(1);
            assertThat(context.budget().snapshot().models()).isZero();
        }
    }
}
