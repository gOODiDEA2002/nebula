package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;

class ToolExecutorTest {
    private static final ToolResultLimits LIMITS = new ToolResultLimits(262144, 16384);
    private static final Map<String, Object> OUTPUT = Map.of("type", "object", "properties", Map.of("label", Map.of("type", "string")),
            "required", List.of("label"), "additionalProperties", false);

    @FunctionalInterface interface SourceCall { AgentToolResult call(ToolInvocation call, AgentExecutionContext context) throws Exception; }

    private static final class Fixture implements AutoCloseable {
        final AtomicLong now = new AtomicLong();
        final AtomicInteger sourceCalls = new AtomicInteger();
        final ToolCatalogSnapshot.Descriptor descriptor = new ToolCatalogSnapshot.Descriptor("lookup", "local-v1", "lookup_wire", "v1", true,
                Set.of("read"), ToolCatalogSnapshot.DataClass.PUBLIC, "v1",
                Map.of("type", "object", "additionalProperties", false), OUTPUT, Map.of());
        final ToolCatalogSnapshot.Identity identity = identity(Set.of("read"));
        final ToolCatalogSnapshot catalog = new ToolCatalogSnapshot(identity, "v1", List.of(descriptor));
        final ExecutionBudget budget = new ExecutionBudget(new ExecutionBudget.Limits(8, 64, 128, 10000, 1000),
                new ExecutionBudget.Deadlines(60000, 90000, 120000, 1), now::get);
        final AgentExecutionContext context = new AgentExecutionContext(identity, budget, new CancellationSignal(), Clock.systemUTC(), "trace");
        final SourceExecutionPool pool = new SourceExecutionPool(2, 2);
        final AgentRunView run;
        SourceCall source = (call, ctx) -> { ctx.toolPermit().remoteAttempt(); return success(call, ctx, "a", Map.of("label", "safe", "secret", "private")); };
        AgentToolPolicy policy = (run, tool, call) -> ToolDecision.allow();
        ToolPlanner planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(1, 0, 0), true);
        ToolResultProjector projector = projector(result -> new ToolProjection(Map.of("label", result.modelView().get("label")), result.artifacts(), result.coverage()));
        Duration timeout = Duration.ofSeconds(2);
        ToolResultLimits limits = LIMITS;

        Fixture() {
            var request = new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", Map.of(),
                    AgentRunRequest.hash("task", "v1", Map.of(), null), null);
            run = new AgentRunView(new AgentRunSnapshot("1.0", "run", 0, "RUNNING", request,
                    new TaskPolicyVersion("task", "v1", "v1", "v1", "v1", "v1"), List.of(descriptor),
                    new AgentBudgetSnapshot(budget.limits(), budget.deadlines(), budget.snapshot(), 0, 2), "VERIFY",
                    Map.of(), List.of(), List.of(), "2026-09-06T00:03:00Z", "2026-09-06T00:02:00Z", 0, null));
        }

        ToolBinding binding() {
            return new ToolBinding(descriptor, new AgentToolSource() {
                public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(descriptor)); }
                public AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext ctx) throws Exception {
                    sourceCalls.incrementAndGet(); return source.call(invocation, ctx);
                }
            }, planner, projector, limits, timeout);
        }

        ToolExecutor executor() { return new ToolExecutor(catalog, List.of(binding()), policy, pool); }
        AgentToolResult execute() { return executor().execute(run, invocation("call"), Set.of("lookup"), context); }
        public void close() { context.close(); pool.close(); }
    }

    private static ToolCatalogSnapshot.Identity identity(Set<String> scopes) {
        return new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope-v1", scopes, Set.of(ToolCatalogSnapshot.DataClass.PUBLIC));
    }

    private static ToolInvocation invocation(String id) { return new ToolInvocation("run", id, "lookup_wire", "v1", "{}"); }

    private static ToolResultProjector projector(java.util.function.Function<AgentToolResult, ToolProjection> mapping) {
        return new ToolResultProjector() {
            public String version() { return "v1"; }
            public ToolProjection project(AgentToolResult raw, AgentExecutionContext ctx) { return mapping.apply(raw); }
        };
    }

    private static AgentToolResult success(ToolInvocation call, AgentExecutionContext ctx, String subject, Map<String, Object> view) {
        var usage = ctx.toolPermit().usage();
        return new AgentToolResult("1.0", call.runId(), call.invocationId(), "lookup", "OK", view, List.of(),
                new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage(subject, "FOUND", true, 1, "NONE", null))),
                new ToolUsage(usage.remoteRequests(), usage.modelCalls(), usage.chargedTokens(), usage.estimatedAttempts()),
                List.of(new SourceTrace("trace", "source", "local-v1", "PASSED", true, "OK", 1, 0, "UNKNOWN", null, null, null)), null);
    }

    private static void noDispatch(Fixture f, AgentToolResult result, String status) {
        assertThat(result.status()).isEqualTo(status);
        assertThat(result.sourceTrace()).allMatch(trace -> !trace.dispatched());
        assertThat(result.usage()).isEqualTo(new ToolUsage(0, 0, 0, 0));
        assertThat(f.sourceCalls).hasValue(0);
        assertThat(ProtocolCodec.modelReply(result, LIMITS)).doesNotContain("private");
        assertThat(f.budget.snapshot().reservedTokens()).isZero();
    }

    @Test void trustedPlanRejectionKeepsSafeReasonAndRetryabilityWithoutDispatch() {
        try (var f = new Fixture()) {
            f.planner = (run, args, ctx) -> { throw new ToolContractRejectedException("PROFILE_INPUT_REQUIRED", true); };
            var result = f.execute();
            noDispatch(f, result, "FAILED");
            assertThat(result.error()).isEqualTo(new ToolError("PROFILE_INPUT_REQUIRED", true));
            assertThat(f.budget.snapshot().tools()).isEqualTo(1);
            assertThat(f.budget.snapshot().remote()).isZero();
            assertThat(ProtocolCodec.modelReply(result, LIMITS)).contains("PROFILE_INPUT_REQUIRED");
        }
    }

    @Test void trustedRejectionAfterDispatchPreservesCostAndPublishesNoObservation() {
        for (String stage : List.of("source", "projection")) {
            try (var f = new Fixture()) {
                if (stage.equals("source")) {
                    f.source = (call, ctx) -> {
                        ctx.toolPermit().remoteAttempt();
                        throw new ToolContractRejectedException("PRODUCT_PROJECTION_REF_NOT_IN_PAGE", true);
                    };
                } else {
                    f.projector = projector(raw -> {
                        throw new ToolContractRejectedException("PRODUCT_PROJECTION_REF_NOT_IN_PAGE", true);
                    });
                }
                var result = f.execute();
                assertThat(result.status()).isEqualTo("FAILED");
                assertThat(result.error()).isEqualTo(new ToolError("PRODUCT_PROJECTION_REF_NOT_IN_PAGE", true));
                assertThat(result.usage().remoteRequests()).isEqualTo(1);
                assertThat(f.budget.snapshot().remote()).isEqualTo(1);
                assertThat(f.budget.snapshot().reservedTokens()).isZero();
                assertThat(result.artifacts()).isEmpty();
                assertThat(result.sourceTrace()).allMatch(SourceTrace::dispatched);
                assertThat(ProtocolCodec.modelReply(result, LIMITS)).doesNotContain("private", "credential");
            }
        }
    }

    @Test void arbitrarySourceAndProjectionExceptionTextRemainsPrivate() {
        for (String stage : List.of("source", "projection")) {
            try (var f = new Fixture()) {
                if (stage.equals("source")) {
                    f.source = (call, ctx) -> {
                        ctx.toolPermit().remoteAttempt();
                        throw new IllegalArgumentException("private credential");
                    };
                } else {
                    f.projector = projector(raw -> { throw new IllegalArgumentException("private credential"); });
                }
                var result = f.execute();
                assertThat(result.error()).isEqualTo(new ToolError("TOOL_EXECUTION_FAILED", false));
                assertThat(result.usage().remoteRequests()).isEqualTo(1);
                assertThat(ProtocolCodec.modelReply(result, LIMITS)).doesNotContain("private", "credential");
            }
        }
    }

    @Test void arbitraryPlanExceptionTextDoesNotBecomeAModelErrorCode() {
        try (var f = new Fixture()) {
            f.planner = (run, args, ctx) -> { throw new IllegalArgumentException("private credential"); };
            var result = f.execute();
            noDispatch(f, result, "FAILED");
            assertThat(result.error()).isEqualTo(new ToolError("TOOL_EXECUTION_FAILED", false));
        }
    }

    @Test void permissionRejectionStillChargesProposalAndNeverChargesRemote() {
        try (var f = new Fixture()) {
            f.policy = (run, tool, call) -> ToolDecision.deny("APP_DENIED");
            var result = f.execute();
            noDispatch(f, result, "DENIED");
            assertThat(result.error().retryable()).isFalse();
            assertThat(f.budget.snapshot().tools()).isEqualTo(1);
            assertThat(f.budget.snapshot().remote()).isZero();
        }
    }

    @Test void approvedSourceUsesTheSameBudgetAndMustPassTheVersionedProjection() {
        try (var f = new Fixture()) {
            var result = f.execute();
            assertThat(result.status()).isEqualTo("OK");
            assertThat(result.modelView()).containsExactlyEntriesOf(Map.of("label", "safe"));
            assertThat(ProtocolCodec.modelReply(result, LIMITS)).doesNotContain("private", "secret", "sourceTrace");
            assertThat(f.sourceCalls).hasValue(1);
            assertThat(result.usage().remoteRequests()).isEqualTo(1);
            assertThat(f.budget.snapshot().tools()).isEqualTo(1);
            assertThat(f.budget.snapshot().reservedRemote()).isZero();
            assertThat(ProtocolCodec.readTool(ProtocolCodec.writeTool(result, LIMITS), LIMITS)).isEqualTo(result);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"unknown", "revision", "identity", "scope", "phase", "policy", "json", "schema", "scopePlan", "budget", "cancel", "deadline"})
    void preflightFailuresCannotDispatch(String kind) {
        try (var f = new Fixture()) {
            var call = invocation("call"); var context = f.context; Set<String> phase = Set.of("lookup");
            String expected = "DENIED";
            switch (kind) {
                case "unknown" -> call = new ToolInvocation("run", "call", "missing", "v1", "{}");
                case "revision" -> call = new ToolInvocation("run", "call", "lookup_wire", "v2", "{}");
                case "identity" -> call = new ToolInvocation("other", "call", "lookup_wire", "v1", "{}");
                case "scope" -> context = new AgentExecutionContext(identity(Set.of()), f.budget, f.context.cancellation(), Clock.systemUTC(), "trace");
                case "phase" -> phase = Set.of();
                case "policy" -> f.policy = (run, tool, invocation) -> ToolDecision.deny("DENIED_BY_APP");
                case "json" -> { call = new ToolInvocation("run", "call", "lookup_wire", "v1", "{"); expected = "FAILED"; }
                case "schema" -> { call = new ToolInvocation("run", "call", "lookup_wire", "v1", "{\"extra\":1}"); expected = "FAILED"; }
                case "scopePlan" -> { f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(1, 0, 0), false); expected = "SCOPE_REJECTED"; }
                case "budget" -> { f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(129, 0, 0), true); expected = "FAILED"; }
                case "cancel" -> { f.context.cancellation().cancel(); expected = "CANCELLED"; }
                case "deadline" -> { f.now.set(60000); expected = "TIMED_OUT"; }
            }
            try (var current = context) { noDispatch(f, f.executor().execute(f.run, call, phase, current), expected); }
        }
    }

    @Test void sameInvocationIdCannotRunTwiceEvenWithDifferentArguments() {
        try (var f = new Fixture()) {
            var executor = f.executor();
            assertThat(executor.execute(f.run, invocation("call"), Set.of("lookup"), f.context).status()).isEqualTo("OK");
            var duplicate = executor.execute(f.run, invocation("call"), Set.of("lookup"), f.context);
            assertThat(duplicate.error().code()).isEqualTo("DUPLICATE_INVOCATION");
            assertThat(f.sourceCalls).hasValue(1);
            assertThat(f.budget.snapshot().tools()).isEqualTo(2);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"subject", "invocation", "tool", "run", "usage", "binding", "output", "projectionCoverage", "modelBytes", "sourceException"})
    void invalidOrUnsafeSourceResultsAreNeverAccepted(String kind) {
        try (var f = new Fixture()) {
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt();
                if (kind.equals("sourceException")) throw new IllegalStateException("private credential value");
                var raw = success(call, ctx, kind.equals("subject") ? "foreign" : "a", Map.of("label", "safe"));
                return new AgentToolResult("1.0", kind.equals("run") ? "other" : raw.runId(),
                        kind.equals("invocation") ? "other" : raw.invocationId(), kind.equals("tool") ? "other" : raw.toolId(),
                        raw.status(), raw.modelView(), raw.artifacts(), raw.coverage(),
                        kind.equals("usage") ? new ToolUsage(0, 0, 0, 0) : raw.usage(),
                        kind.equals("binding") ? List.of(new SourceTrace("t", "s", "other", "PASSED", true, "OK", 1, 0, "UNKNOWN", null, null, null)) : raw.sourceTrace(), null);
            };
            if (kind.equals("output")) f.projector = projector(raw -> new ToolProjection(Map.of("secret", "private"), List.of(), raw.coverage()));
            if (kind.equals("projectionCoverage")) f.projector = projector(raw -> new ToolProjection(raw.modelView(), List.of(),
                    new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage("other", "FOUND", true, 1, "NONE", null)))));
            if (kind.equals("modelBytes")) f.projector = projector(raw -> new ToolProjection(Map.of("label", "x".repeat(17000)), List.of(), raw.coverage()));
            var result = f.execute();
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.modelView()).isEmpty();
            assertThat(result.usage().remoteRequests()).isEqualTo(1);
            assertThat(result.sourceTrace()).allMatch(SourceTrace::dispatched);
            assertThat(ProtocolCodec.modelReply(result, LIMITS)).doesNotContain("private");
        }
    }

    @Test void aSourceCannotClaimAReusedObservationOnItsOwn() {
        try (var f = new Fixture()) {
            f.source = (call, ctx) -> new AgentToolResult("1.0", "run", call.invocationId(), "lookup", "OK", Map.of("label", "safe"), List.of(),
                    new ToolCoverage(1, 1, 1, true, "NONE", List.of(new SubjectCoverage("a", "FOUND", true, 1, "NONE", null))), new ToolUsage(0, 0, 0, 0),
                    List.of(new SourceTrace("trace", "source", "local-v1", "PASSED", false, "OK", 1, 0, "UNKNOWN", null, null, null, "earlier")), null);
            var result = f.execute();
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.error().code()).isEqualTo("SOURCE_REUSE_CLAIMED");
            assertThat(result.modelView()).isEmpty();
            assertThat(result.sourceTrace()).allMatch(trace -> !trace.reused());
            assertThat(f.sourceCalls).hasValue(1);
        }
    }

    @Test void childModelFailureIsRecordedAndUnconfirmedUsageIsSettled() {
        try (var f = new Fixture()) {
            f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(0, 1, 100), true);
            f.source = (call, ctx) -> {
                var model = ctx.toolPermit().model(100); model.start();
                throw new IllegalStateException("HTTP 502 private response");
            };
            var result = f.execute();
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.usage()).isEqualTo(new ToolUsage(0, 1, 100, 1));
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(100);
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
        }
    }

    @Test void timeoutSettlesAChildAndPreventsItsLateSendWithoutCancellingTheRun() throws Exception {
        try (var f = new Fixture()) {
            var stopped = new CountDownLatch(1);
            f.timeout = Duration.ofMillis(100);
            f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(0, 1, 100), true);
            f.source = (call, ctx) -> {
                var model = ctx.toolPermit().model(100); model.start();
                try { new CountDownLatch(1).await(); return null; } finally { stopped.countDown(); }
            };
            var result = f.execute();
            assertThat(result.status()).isEqualTo("TIMED_OUT");
            assertThat(result.usage()).isEqualTo(new ToolUsage(0, 1, 100, 1));
            assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(f.context.cancellation().isCancelled()).isFalse();
            assertThat(f.budget.snapshot().stopReason()).isNull();
        }
    }

    @Test void runCancellationStopsTheSourceAndRetainsActualCost() throws Exception {
        try (var f = new Fixture(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(1); var stopped = new CountDownLatch(1);
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt(); entered.countDown();
                try { new CountDownLatch(1).await(); return null; } finally { stopped.countDown(); }
            };
            var pending = callers.submit(f::execute);
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            f.context.cancellation().cancel();
            var result = pending.get(1, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo("CANCELLED");
            assertThat(result.usage().remoteRequests()).isEqualTo(1);
            assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void returnedValueAfterTheRunDeadlineIsDiscarded() {
        try (var f = new Fixture()) {
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt(); var result = success(call, ctx, "a", Map.of("label", "late"));
                f.now.set(60000); return result;
            };
            var result = f.execute();
            assertThat(result.status()).isEqualTo("TIMED_OUT");
            assertThat(result.modelView()).isEmpty();
            assertThat(result.usage().remoteRequests()).isEqualTo(1);
        }
    }

    @Test void aChildContextCannotUseAnotherRunsBudgetPermit() {
        try (var first = new Fixture(); var second = new Fixture(); var permit = second.budget.proposal()) {
            assertThatThrownBy(() -> first.context.forTool(permit, new CancellationSignal())).hasMessage("TOOL_BUDGET_MISMATCH");
        }
    }

    @Test void allCatalogBindingsAndProjectionVersionsMustBeExplicit() {
        try (var f = new Fixture()) {
            assertThatThrownBy(() -> new ToolExecutor(f.catalog, List.of(), f.policy, f.pool)).hasMessage("EXECUTOR_BINDING_MISSING");
            assertThatThrownBy(() -> new ToolExecutor(f.catalog, List.of(f.binding(), f.binding()), f.policy, f.pool)).hasMessage("EXECUTOR_BINDING_MISMATCH");
            f.projector = new ToolResultProjector() {
                public String version() { return "wrong"; }
                public ToolProjection project(AgentToolResult result, AgentExecutionContext context) { throw new AssertionError(); }
            };
            assertThatThrownBy(f::binding).hasMessage("PROJECTION_VERSION_MISMATCH");
        }
    }

    @Test void parallelBatchReservesBeforeDispatchAndReturnsInOriginalOrderWithSeparateUsage() {
        try (var f = new Fixture()) {
            var bothEntered = new CyclicBarrier(2);
            var secondFinished = new CountDownLatch(1);
            var completed = new java.util.concurrent.CopyOnWriteArrayList<String>();
            f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(1, 1, 100), true);
            f.source = (call, ctx) -> {
                assertThat(ctx.budget().snapshot().tools()).isEqualTo(2);
                ctx.toolPermit().remoteAttempt();
                try (var model = ctx.toolPermit().model(100)) {
                    model.start(); bothEntered.await(1, TimeUnit.SECONDS);
                    if (call.invocationId().equals("first")) {
                        assertThat(secondFinished.await(1, TimeUnit.SECONDS)).isTrue();
                        model.settle(new ExecutionBudget.Usage(50L, 30L, 80L));
                    } else {
                        model.settle(new ExecutionBudget.Usage(10L, 20L, 30L));
                        completed.add(call.invocationId()); secondFinished.countDown();
                    }
                }
                if (call.invocationId().equals("first")) completed.add(call.invocationId());
                return success(call, ctx, "a", Map.of("label", "safe"));
            };
            var results = f.executor().executeBatch(f.run, List.of(invocation("first"), invocation("second")), Set.of("lookup"), f.context, true);
            assertThat(completed).containsExactly("second", "first");
            assertThat(results).extracting(AgentToolResult::invocationId).containsExactly("first", "second");
            assertThat(results).extracting(AgentToolResult::status).containsOnly("OK");
            assertThat(results).extracting(result -> result.usage().chargedTokens()).containsExactly(80L, 30L);
            assertThat(f.budget.snapshot().chargedTokens()).isEqualTo(110);
            assertThat(f.budget.snapshot().reservedTokens()).isZero();
        }
    }

    @Test void serialBatchAlsoReservesAllPlansBeforeTheFirstSourceCanSpendOrReleaseThem() {
        try (var f = new Fixture()) {
            f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(70, 0, 0), true);
            f.source = (call, ctx) -> {
                assertThat(ctx.budget().snapshot().tools()).isEqualTo(2);
                ctx.toolPermit().remoteAttempt();
                return success(call, ctx, "a", Map.of("label", "safe"));
            };
            var results = f.executor().executeBatch(f.run, List.of(invocation("first"), invocation("second")), Set.of("lookup"), f.context, false);
            assertThat(results).extracting(AgentToolResult::status).containsExactly("OK", "FAILED");
            assertThat(results.get(1).error().code()).isEqualTo("REMOTE_LIMIT");
            assertThat(results.get(1).sourceTrace()).allMatch(trace -> !trace.dispatched());
            assertThat(f.sourceCalls).hasValue(1);
            assertThat(f.budget.snapshot().reservedRemote()).isZero();
        }
    }

    @Test void interruptingBatchCallerStopsAllWaitingCallsAndSettlesTheirActualCosts() throws Exception {
        try (var f = new Fixture(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(2); var stopped = new CountDownLatch(2);
            var batchThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt(); entered.countDown();
                try { new CountDownLatch(1).await(); return null; } finally { stopped.countDown(); }
            };
            var pending = callers.submit(() -> {
                batchThread.set(Thread.currentThread());
                var results = f.executor().executeBatch(f.run, List.of(invocation("first"), invocation("second")), Set.of("lookup"), f.context, true);
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                return results;
            });
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            batchThread.get().interrupt();
            var results = pending.get(1, TimeUnit.SECONDS);
            assertThat(results).extracting(AgentToolResult::status).containsOnly("CANCELLED");
            assertThat(results).allMatch(result -> result.usage().remoteRequests() == 1);
            assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(f.budget.snapshot().reservedRemote()).isZero();
        }
    }

    @Test void batchCannotCreateAnUnboundedSetOfWaiters() {
        try (var f = new Fixture()) {
            var executor = f.executor();
            assertThatThrownBy(() -> executor.executeBatch(f.run, List.of(), Set.of("lookup"), f.context, true)).hasMessage("TOOL_BATCH_LIMIT");
            assertThatThrownBy(() -> executor.executeBatch(f.run, java.util.Collections.nCopies(129, invocation("call")),
                    Set.of("lookup"), f.context, true)).hasMessage("TOOL_BATCH_LIMIT");
            assertThat(f.budget.snapshot().tools()).isZero();
        }
    }

    @Test void anUndeliverableFailureEnvelopeStopsBeforeDispatchInsteadOfDroppingSubjects() {
        try (var f = new Fixture()) {
            f.limits = new ToolResultLimits(262144, 32);
            assertThatThrownBy(f::execute).isInstanceOf(ToolResultLimitException.class).hasMessage("TOOL_RESPONSE_LIMIT");
            assertThat(f.sourceCalls).hasValue(0);
            assertThat(f.budget.snapshot().reservedRemote()).isZero();
            assertThat(f.budget.snapshot().tools()).isEqualTo(1);
        }
    }

    @Test void fatalBatchPreparationReleasesEarlierReservationsWithoutSendingAnySource() {
        try (var f = new Fixture()) {
            var plans = new AtomicInteger();
            f.planner = (run, args, ctx) -> new ToolCallPlan(plans.incrementAndGet() == 1 ? List.of("a")
                    : java.util.stream.IntStream.range(0, 2000).mapToObj(i -> "subject-" + i).toList(), new ExecutionBudget.Cost(1, 0, 0), true);
            assertThatThrownBy(() -> f.executor().executeBatch(f.run, List.of(invocation("first"), invocation("second")),
                    Set.of("lookup"), f.context, true)).isInstanceOf(ToolResultLimitException.class);
            assertThat(f.sourceCalls).hasValue(0);
            assertThat(f.budget.snapshot().reservedRemote()).isZero();
            assertThat(f.budget.snapshot().tools()).isEqualTo(2);
        }
    }

    @Test void aSuccessfulExhaustedEmptyQueryRemainsEmptyRatherThanFailed() {
        try (var f = new Fixture()) {
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt();
                return new AgentToolResult("1.0", "run", call.invocationId(), "lookup", "EMPTY", Map.of("label", "no records"), List.of(),
                        new ToolCoverage(1, 0, 0, true, "NONE", List.of(new SubjectCoverage("a", "EMPTY", true, 0, "NONE", null))),
                        new ToolUsage(1, 0, 0, 0), List.of(new SourceTrace("t", "source", "local-v1", "PASSED", true,
                        "EMPTY", 0, 1, "UNKNOWN", null, null, null)), null);
            };
            var result = f.execute();
            assertThat(result.status()).isEqualTo("EMPTY");
            assertThat(result.coverage().complete()).isTrue();
            assertThat(result.usage().remoteRequests()).isEqualTo(1);
        }
    }

    @Test void partialResultRetainsEverySubjectAndEachSourceStatusButNotPrivateErrorText() {
        try (var f = new Fixture()) {
            f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a", "b"), new ExecutionBudget.Cost(2, 0, 0), true);
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt(); ctx.toolPermit().remoteAttempt();
                return new AgentToolResult("1.0", "run", call.invocationId(), "lookup", "PARTIAL", Map.of("label", "partial"), List.of(),
                        new ToolCoverage(2, 1, 1, false, "SOURCE_PARTIAL", List.of(new SubjectCoverage("a", "FOUND", true, 1, "NONE", null),
                                new SubjectCoverage("b", "FAILED", false, 0, "SOURCE_PARTIAL", null))), new ToolUsage(2, 0, 0, 0),
                        List.of(new SourceTrace("t1", "s1", "local-v1", "PASSED", true, "OK", 1, 1, "KNOWN", "v1", null, null),
                                new SourceTrace("t2", "s2", "local-v1", "PASSED", true, "FAILED", 0, 1, "UNKNOWN", null, null, "SOURCE_FAILED")),
                        new ToolError("private value", false));
            };
            var result = f.execute();
            assertThat(result.status()).isEqualTo("PARTIAL");
            assertThat(result.coverage().requested()).isEqualTo(2);
            assertThat(result.coverage().subjects()).extracting(SubjectCoverage::state).containsExactly("FOUND", "FAILED");
            assertThat(result.sourceTrace()).extracting(SourceTrace::status).containsExactly("OK", "FAILED");
            assertThat(ProtocolCodec.modelReply(result, LIMITS)).doesNotContain("private");
        }
    }

    @Test void failedResultPreservesPerSourceFailureAndDispatchEvidence() {
        try (var f = new Fixture()) {
            f.planner = (run, args, ctx) -> new ToolCallPlan(List.of("a"), new ExecutionBudget.Cost(1, 0, 0), true);
            f.source = (call, ctx) -> {
                ctx.toolPermit().remoteAttempt();
                return new AgentToolResult("1.0", "run", call.invocationId(), "lookup", "FAILED", Map.of("secret", "private"), List.of(),
                        new ToolCoverage(1, 0, 0, false, "SOURCE_FAILED", List.of(new SubjectCoverage("a", "FAILED", false, 0, "SOURCE_FAILED", null))),
                        new ToolUsage(1, 0, 0, 0), List.of(
                                new SourceTrace("t1", "timed-out-source", "local-v1", "PASSED", true, "TIMED_OUT", 0, 12, "KNOWN", "v2", null, "private"),
                                new SourceTrace("t2", "not-sent-source", "local-v1", "PASSED", false, "FAILED", 0, 0, "UNKNOWN", null, null, "private")),
                        new ToolError("private", false));
            };
            var result = f.execute();
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.sourceTrace()).extracting(SourceTrace::dispatched).containsExactly(true, false);
            assertThat(result.sourceTrace()).extracting(SourceTrace::status).containsExactly("TIMED_OUT", "FAILED");
            assertThat(result.sourceTrace().getFirst().sourceVersion()).isEqualTo("v2");
            assertThat(ProtocolCodec.writeTool(result, LIMITS)).doesNotContain("private");
            assertThat(result.usage().remoteRequests()).isEqualTo(1);
        }
    }
}
