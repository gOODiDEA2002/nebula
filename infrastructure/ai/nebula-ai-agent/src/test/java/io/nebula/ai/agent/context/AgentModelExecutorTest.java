package io.nebula.ai.agent.context;

import io.nebula.ai.agent.api.AgentAttemptLedger;
import io.nebula.ai.agent.api.AgentModelGateway;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.metrics.MicrometerAgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.RepeatedTest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class AgentModelExecutorTest {
    private static final AgentModelProfile PROFILE = new AgentModelProfile("test", "model", 50, 1000, Duration.ofSeconds(2));
    private static final ChatRequest REQUEST = ChatRequest.builder().model("model").maxTokens(50).messages(List.of(ChatMessage.user("test"))).build();
    private static final ModelInputMeter METER = new ModelInputMeter() {
        public String id() { return "test-only-bound"; }
        public long tokenUpperBound(ChatRequest request) { return 200; }
    };
    private static final class Fixture implements AutoCloseable {
        final AtomicLong now = new AtomicLong();
        final ExecutionBudget budget = new ExecutionBudget(new ExecutionBudget.Limits(8, 8, 20, 10000, 1000),
                new ExecutionBudget.Deadlines(60000, 90000, 120000, 1), now::get);
        final AgentExecutionContext context = new AgentExecutionContext(new ToolCatalogSnapshot.Identity("run", "app", "svc", "user", "scope",
                Set.of("read"), Set.of(ToolCatalogSnapshot.DataClass.PUBLIC)), budget, new CancellationSignal(), Clock.systemUTC(), "trace");
        final SourceExecutionPool pool = new SourceExecutionPool(1, 2);
        final RecordingLedger ledger = new RecordingLedger();
        AgentModelExecutor executor(AgentModelGateway gateway) { return new AgentModelExecutor(gateway, METER, pool, ledger); }
        public void close() { context.close(); pool.close(); }
    }

    /** 测试用账本：记录 opened/settled 的顺序，可注入写失败；不代表持久化实现。 */
    static class RecordingLedger implements AgentAttemptLedger {
        final List<Attempt> opened = new ArrayList<>();
        final List<ExecutionBudget.Settlement> settled = new ArrayList<>();
        final List<String> order = new ArrayList<>();
        boolean failOpened; boolean failSettled;
        public void opened(Attempt attempt) {
            if (failOpened) throw new IllegalStateException("ledger down");
            opened.add(attempt); order.add("opened");
        }
        public void settled(Attempt attempt, ExecutionBudget.Settlement settlement, Instant at) {
            if (failSettled) throw new IllegalStateException("ledger down");
            assertThat(attempt.attemptId()).isEqualTo(opened.getLast().attemptId());
            settled.add(settlement); order.add("settled");
        }
        long unsettledUpperBound() {
            return opened.stream().skip(settled.size()).mapToLong(Attempt::tokenUpperBound).sum();
        }
    }

    @Test void exactUsageIsSettledOnceAndTheGatewayReceivesTheSameExecutionIdentity() throws Exception {
        try (var f = new Fixture()) {
            var response = f.executor((request, ctx) -> {
                assertThat(ctx.executionId()).isEqualTo(f.context.executionId());
                assertThat(f.budget.snapshot().models()).isZero();
                ctx.modelPermit().start();
                return ChatResponse.builder().content("ok").usage(new ChatResponse.Usage(11, 7, 18)).build();
            }).call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION);
            assertThat(response.getContent()).isEqualTo("ok");
            assertThat(f.budget.snapshot().models()).isEqualTo(1);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(18);
            assertThat(f.budget.snapshot().estimatedAttempts()).isZero();
            assertThat(f.budget.snapshot().reservedModels()).isZero();
        }
    }

    @Test void unknownUsageAndTransportFailureConservativelyChargeOnlyStartedAttempts() throws Exception {
        try (var f = new Fixture()) {
            f.executor((request, ctx) -> { ctx.modelPermit().start(); return ChatResponse.simple("ok"); })
                    .call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION);
            assertThatThrownBy(() -> f.executor((request, ctx) -> { ctx.modelPermit().start(); throw new java.io.IOException("private body"); })
                    .call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION)).isInstanceOf(java.io.IOException.class);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(400);
            assertThat(f.budget.snapshot().estimatedAttempts()).isEqualTo(2);
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
        }
    }

    @Test void aGatewayThatNeverStartsCannotClaimACompletedModelCall() {
        try (var f = new Fixture()) {
            assertThatThrownBy(() -> f.executor((request, ctx) -> ChatResponse.simple("not sent"))
                    .call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION)).hasMessage("MODEL_NOT_DISPATCHED");
            assertThat(f.budget.snapshot().models()).isZero();
            assertThat(f.budget.snapshot().chargedTokens()).isZero();
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
        }
    }

    @Test void uncheckedProviderFailureHasModelOriginAndSettlesTheStartedAttempt() {
        try (var f = new Fixture()) {
            assertThatThrownBy(() -> f.executor((request, ctx) -> {
                ctx.modelPermit().start(); throw new IllegalArgumentException("private provider error");
            }).call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION))
                    .hasMessage("MODEL_FAILED").hasCauseInstanceOf(IllegalArgumentException.class);
            assertThat(f.budget.snapshot().models()).isEqualTo(1);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(200);
            assertThat(f.budget.snapshot().estimatedAttempts()).isEqualTo(1);
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
        }
    }

    @Test void finalizationMayUseItsProtectedTimeAfterExecutionDeadline() throws Exception {
        try (var f = new Fixture()) {
            f.now.set(61000);
            f.executor((request, ctx) -> { ctx.requireActive(); ctx.modelPermit().start(); return ChatResponse.simple("finish"); })
                    .call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.FINALIZATION);
            assertThat(f.budget.snapshot().models()).isEqualTo(1);
            assertThat(f.budget.snapshot().finalReserved()).isFalse();
        }
    }

    @Test void contextLimitAndModelMismatchRejectBeforeGatewayOrBudgetUse() {
        try (var f = new Fixture()) {
            var sent = new AtomicInteger();
            var executor = f.executor((request, ctx) -> { sent.incrementAndGet(); return ChatResponse.simple("bad"); });
            assertThatThrownBy(() -> executor.call(REQUEST, f.context,
                    new AgentModelProfile("small", "model", 50, 100, Duration.ofSeconds(1)), ExecutionBudget.Purpose.EXECUTION)).hasMessage("CONTEXT_LIMIT");
            assertThatThrownBy(() -> executor.call(REQUEST, f.context,
                    new AgentModelProfile("wrong", "other", 50, 1000, Duration.ofSeconds(1)), ExecutionBudget.Purpose.EXECUTION)).hasMessage("MODEL_PROFILE_MISMATCH");
            assertThat(sent).hasValue(0);
            assertThat(f.budget.snapshot().models()).isZero();
        }
    }

    @Test void childModelSharesTheToolReceiptAndCannotBorrowFinalizationCapacity() throws Exception {
        try (var f = new Fixture(); var tool = f.budget.tool(new ExecutionBudget.Cost(1, 1, 200));
             var child = f.context.forTool(tool, new CancellationSignal())) {
            var executor = f.executor((request, ctx) -> { ctx.modelPermit().start(); return ChatResponse.builder().content("ok")
                    .usage(new ChatResponse.Usage(10, 10, 20)).build(); });
            assertThatThrownBy(() -> executor.call(REQUEST, child, PROFILE, ExecutionBudget.Purpose.FINALIZATION)).hasMessage("TOOL_FINALIZATION_DENIED");
            executor.call(REQUEST, child, PROFILE, ExecutionBudget.Purpose.EXECUTION);
            assertThat(tool.usage().modelCalls()).isEqualTo(1);
            assertThat(tool.usage().chargedTokens()).isEqualTo(20);
            assertThat(f.budget.snapshot().models()).isEqualTo(1);
        }
    }

    @Test void cancellationStopsTransportAndSettlesItsStartedPermit() throws Exception {
        try (var f = new Fixture()) {
            var entered = new CountDownLatch(1); var interrupted = new CountDownLatch(1);
            var executor = f.executor((request, ctx) -> {
                ctx.modelPermit().start(); entered.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException stopped) { interrupted.countDown(); throw stopped; }
                return ChatResponse.simple("unreachable");
            });
            var outcome = CompletableFuture.runAsync(() -> {
                try { executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION); }
                catch (Exception expected) { throw new CompletionException(expected); }
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            f.context.cancellation().cancel();
            assertThatThrownBy(() -> outcome.get(2, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(f.budget.snapshot().models()).isEqualTo(1);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(200);
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
        }
    }

    // ---- N2 四类成本上界场景：失败、响应丢失、取消、崩溃 ----

    @Test void failedAttemptIsRecordedInTheLedgerBeforeDispatchAndSettledUnknownAtTheUpperBound() {
        try (var f = new Fixture()) {
            assertThatThrownBy(() -> f.executor((request, ctx) -> {
                assertThat(f.ledger.order).as("发送前账本已记录 opened").containsExactly("opened");
                ctx.modelPermit().start(); throw new IllegalArgumentException("provider failure");
            }).call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION)).hasMessage("MODEL_FAILED");
            assertThat(f.ledger.order).containsExactly("opened", "settled");
            var attempt = f.ledger.opened.getFirst();
            assertThat(attempt.runId()).isEqualTo("run");
            assertThat(attempt.executionId()).isEqualTo(f.context.executionId());
            assertThat(attempt.profileId()).isEqualTo("test");
            assertThat(attempt.tokenUpperBound()).isEqualTo(200);
            assertThat(f.ledger.settled.getFirst()).isEqualTo(new ExecutionBudget.Settlement(200, 200, ExecutionBudget.Basis.UNKNOWN, true));
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(200);
        }
    }

    @Test void lostResponseTimesOutAndIsChargedAtTheUpperBoundExactlyOnce() {
        try (var f = new Fixture()) {
            var sent = new AtomicInteger();
            var gateway = (AgentModelGateway) (request, ctx) -> {
                ctx.modelPermit().start(); sent.incrementAndGet();
                new CountDownLatch(1).await();
                return ChatResponse.simple("unreachable");
            };
            var profile = new AgentModelProfile("test", "model", 50, 1000, Duration.ofMillis(200));
            assertThatThrownBy(() -> f.executor(gateway).call(REQUEST, f.context, profile, ExecutionBudget.Purpose.EXECUTION))
                    .isInstanceOf(Exception.class);
            assertThat(sent).as("响应丢失不触发隐藏重试").hasValue(1);
            assertThat(f.budget.snapshot().models()).isEqualTo(1);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(200);
            assertThat(f.budget.snapshot().estimatedAttempts()).isEqualTo(1);
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
            assertThat(f.ledger.settled).containsExactly(new ExecutionBudget.Settlement(200, 200, ExecutionBudget.Basis.UNKNOWN, true));
        }
    }

    @RepeatedTest(100) void cancelledAttemptKeepsItsConservativeChargeAndALateReceiptIsIgnoredWithoutRetry() throws Exception {
        try (var f = new Fixture()) {
            var entered = new CountDownLatch(1); var sent = new AtomicInteger();
            var late = new CompletableFuture<ExecutionBudget.Settlement>();
            var executor = f.executor((request, ctx) -> {
                var permit = ctx.modelPermit(); permit.start(); sent.incrementAndGet(); entered.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException stopped) {
                    // 传输被取消后，供应商收据才到达：按 D-2 迟到收据不改写账本。
                    late.complete(permit.settle(new ExecutionBudget.Usage(10L, 5L, 15L)));
                    throw stopped;
                }
                return ChatResponse.simple("unreachable");
            });
            var outcome = CompletableFuture.runAsync(() -> {
                try { executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION); }
                catch (Exception expected) { throw new CompletionException(expected); }
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            f.context.cancellation().cancel();
            assertThatThrownBy(() -> outcome.get(2, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
            assertThat(late.get(2, TimeUnit.SECONDS).accepted()).isFalse();
            assertThat(sent).hasValue(1);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(200);
            assertThat(f.budget.snapshot().estimatedAttempts()).isEqualTo(1);
            assertThat(f.ledger.settled).containsExactly(new ExecutionBudget.Settlement(200, 200, ExecutionBudget.Basis.UNKNOWN, true));
        }
    }

    @Test void crashWindowLeavesAnOpenLedgerRecordWhoseCostIsTheUpperBoundNeverZero() {
        try (var f = new Fixture()) {
            // 模拟进程在收到收据前死亡：结清写入失败，账本里只剩 opened。
            f.ledger.failSettled = true;
            f.executor((request, ctx) -> { ctx.modelPermit().start(); return ChatResponse.builder().content("ok")
                    .usage(new ChatResponse.Usage(10, 10, 20)).build(); });
            assertThatCode(() -> f.executor((request, ctx) -> { ctx.modelPermit().start(); return ChatResponse.builder().content("ok")
                    .usage(new ChatResponse.Usage(10, 10, 20)).build(); }).call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION))
                    .as("结清写失败不改变运行结果").doesNotThrowAnyException();
            assertThat(f.ledger.opened).hasSize(1);
            assertThat(f.ledger.settled).isEmpty();
            assertThat(f.ledger.unsettledUpperBound()).isEqualTo(200);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(20);
        }
    }

    @Test void anUnavailableLedgerPreventsDispatchAndReleasesTheReservation() {
        try (var f = new Fixture()) {
            f.ledger.failOpened = true;
            var sent = new AtomicInteger();
            assertThatThrownBy(() -> f.executor((request, ctx) -> { sent.incrementAndGet(); ctx.modelPermit().start(); return ChatResponse.simple("x"); })
                    .call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION))
                    .hasMessage("ATTEMPT_LEDGER_UNAVAILABLE").hasCauseInstanceOf(IllegalStateException.class);
            assertThat(sent).hasValue(0);
            assertThat(f.budget.snapshot().models()).isZero();
            assertThat(f.budget.snapshot().reservedModels()).isZero();
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
            assertThat(f.ledger.opened).isEmpty();
            assertThat(f.ledger.settled).isEmpty();
        }
    }

    @Test void queueTimeoutIsSettledAsNotDispatchedWithZeroCharge() throws Exception {
        try (var f = new Fixture()) {
            var entered = new CountDownLatch(1);
            var blocker = CompletableFuture.runAsync(() -> {
                try { f.executor((request, ctx) -> { ctx.modelPermit().start(); entered.countDown(); new CountDownLatch(1).await(); return null; })
                        .call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION); }
                catch (Exception expected) { throw new CompletionException(expected); }
            });
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var profile = new AgentModelProfile("test", "model", 50, 1000, Duration.ofMillis(100));
                assertThatThrownBy(() -> f.executor((request, ctx) -> ChatResponse.simple("never")).call(REQUEST, f.context, profile, ExecutionBudget.Purpose.EXECUTION))
                        .isInstanceOf(Exception.class);
                assertThat(f.ledger.settled).contains(new ExecutionBudget.Settlement(200, 0, ExecutionBudget.Basis.NOT_DISPATCHED, true));
                assertThat(f.budget.snapshot().models()).isEqualTo(1);
            } finally {
                f.context.cancellation().cancel();
                assertThatThrownBy(() -> blocker.get(2, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
            }
        }
    }

    /**
     * {@link CancellationException} 是 {@link IllegalStateException} 的子类且消息为空。指标分支必须原样抛回，
     * 否则运行侧读不到取消语义，会把被取消的运行判成 TASK_FAILED。
     */
    @Test void aCancelDuringTheTransportPropagatesCancellationUnchangedWhileMetricsAreRecorded() {
        var registry = new SimpleMeterRegistry();
        try (var f = new Fixture()) {
            var executor = new AgentModelExecutor((request, ctx) -> {
                ctx.modelPermit().start();
                ctx.cancellation().cancel();
                throw new IllegalStateException("test-only provider failure after cancel");
            }, METER, f.pool, f.ledger, new MicrometerAgentMetrics(registry));
            var thrown = catchThrowable(() -> executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION));
            assertThat(thrown).isInstanceOf(CancellationException.class);
            assertThat(thrown.getMessage()).isNull();
            assertThat(registry.find(MicrometerAgentMetrics.BUDGET_REJECTIONS).counters()).isEmpty();
            assertThat(registry.find(MicrometerAgentMetrics.MODEL_TIMER).timers()).isNotEmpty();
            assertThat(f.ledger.settled).hasSize(1);
        } finally {
            registry.close();
        }
    }

    @Test void modelProfilesWithoutASafeUpperBoundAreRejectedAtAdmission() {
        assertThatThrownBy(() -> new AgentModelProfile("p", "m", 50, AgentModelProfile.MAX_CONTEXT_TOKENS + 1, Duration.ofSeconds(1))).hasMessage("INVALID_MODEL_PROFILE");
        assertThatThrownBy(() -> new AgentModelProfile("p", "m", AgentModelProfile.MAX_OUTPUT_TOKENS + 1, Long.MAX_VALUE, Duration.ofSeconds(1))).hasMessage("INVALID_MODEL_PROFILE");
        assertThatThrownBy(() -> new AgentModelProfile("p", "m", 50, 1000, AgentModelProfile.MAX_TIMEOUT.plusMillis(1))).hasMessage("INVALID_MODEL_PROFILE");
        assertThatCode(() -> new AgentModelProfile("p", "m", AgentModelProfile.MAX_OUTPUT_TOKENS, AgentModelProfile.MAX_CONTEXT_TOKENS, AgentModelProfile.MAX_TIMEOUT)).doesNotThrowAnyException();
    }

    private static void awaitRelease(CountDownLatch release) {
        while (release.getCount() != 0) {
            try { release.await(); } catch (InterruptedException ignored) { /* 模拟不响应中断的数据库 */ }
        }
    }

    @Test @Timeout(5) void timedOutRegistrationKeepsItsSlotAndNeverTriggersALateSend() throws Exception {
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var sent = new AtomicInteger();
        var registrations = new AtomicInteger();
        var ledger = new RecordingLedger() {
            @Override public void opened(Attempt a) {
                registrations.incrementAndGet();
                awaitRelease(release);
                super.opened(a);
                exited.countDown();
            }
        };
        var shortProfile = new AgentModelProfile("test", "model", 50, 1000, Duration.ofMillis(100));
        var registry = new SimpleMeterRegistry();
        try (var f = new Fixture(); AutoCloseable cleanup = registry::close;
             var executor = new AgentModelExecutor((r, c) -> { sent.incrementAndGet(); return null; }, METER,
                     f.pool, ledger, new MicrometerAgentMetrics(registry), 1, 0)) {
            try {
                assertThatThrownBy(() -> executor.call(REQUEST, f.context, shortProfile, ExecutionBudget.Purpose.EXECUTION))
                        .hasMessage("ATTEMPT_LEDGER_UNAVAILABLE").hasCauseInstanceOf(TimeoutException.class);
                assertThatThrownBy(() -> executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION))
                        .hasMessage("ATTEMPT_LEDGER_UNAVAILABLE").hasCauseInstanceOf(RejectedExecutionException.class);
                assertThat(f.budget.snapshot().reservedTokens()).isZero();
                assertThat(f.pool.active()).isZero();
                executor.close();
            } finally { release.countDown(); }
            assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION))
                    .hasMessage("ATTEMPT_LEDGER_UNAVAILABLE");
            assertThat(registrations).hasValue(1);
            assertThat(sent).hasValue(0);
            assertThat(ledger.settled).isEmpty();
        }
    }

    @Test @Timeout(5) void settlementTimeoutKeepsResponseAndUsageAndCountsOnlyOnce() throws Exception {
        var release = new CountDownLatch(1);
        var ledger = new RecordingLedger() {
            @Override public void settled(Attempt a, ExecutionBudget.Settlement s, Instant at) {
                awaitRelease(release);
                super.settled(a, s, at);
            }
        };
        var registry = new SimpleMeterRegistry();
        try (var f = new Fixture(); AutoCloseable cleanup = registry::close;
             var executor = new AgentModelExecutor((r, c) -> {
                 c.modelPermit().start();
                 return ChatResponse.builder().content("ok").usage(new ChatResponse.Usage(1, 2, 3)).build();
             }, METER, f.pool, ledger, new MicrometerAgentMetrics(registry))) {
            var response = executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION);
            assertThat(response.getContent()).isEqualTo("ok");
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(3);
            assertThat(registry.get(MicrometerAgentMetrics.LEDGER_FAILURES).counter().count()).isEqualTo(1);
        } finally { release.countDown(); }
    }

    @Test void registrationConsumesPartOfTheSameModelDeadline() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ledger = new RecordingLedger() {
            @Override public void opened(Attempt a) {
                entered.countDown();
                awaitRelease(release);
                super.opened(a);
            }
        };
        var profile = new AgentModelProfile("test", "model", 50, 1000, Duration.ofMillis(500));
        try (var f = new Fixture(); var executor = new AgentModelExecutor((r, c) -> {
            c.modelPermit().start();
            Thread.sleep(350);
            return ChatResponse.simple("late");
        }, METER, f.pool, ledger)) {
            var task = new FutureTask<>(() -> executor.call(REQUEST, f.context, profile, ExecutionBudget.Purpose.EXECUTION));
            Thread.startVirtualThread(task);
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(250);
            } finally { release.countDown(); }
            assertThatThrownBy(() -> task.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(TimeoutException.class);
            assertThat(ledger.settled).containsExactly(new ExecutionBudget.Settlement(200, 200, ExecutionBudget.Basis.UNKNOWN, true));
        }
    }

    @Test void cancellationDuringRegistrationReleasesTheReservation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ledger = new RecordingLedger() {
            @Override public void opened(Attempt a) { entered.countDown(); awaitRelease(release); }
        };
        try (var f = new Fixture(); var executor = new AgentModelExecutor((r, c) -> fail("unexpected dispatch"), METER, f.pool, ledger)) {
            var task = new FutureTask<>(() -> executor.call(REQUEST, f.context, PROFILE, ExecutionBudget.Purpose.EXECUTION));
            Thread.startVirtualThread(task);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            f.context.cancellation().cancel();
            assertThatThrownBy(() -> task.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(CancellationException.class);
            assertThat(ledger.settled).isEmpty();
            assertThat(f.budget.snapshot().reservedModels()).isZero();
        } finally { release.countDown(); }
    }
}
