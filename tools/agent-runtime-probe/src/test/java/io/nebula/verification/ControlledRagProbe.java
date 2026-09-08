package io.nebula.verification;

import io.nebula.ai.rag.fusion.RrfFusionStrategy;
import io.nebula.ai.rag.retriever.RetrievalResult;
import io.nebula.ai.rag.transform.QueryVariant;
import io.nebula.ai.rag.transform.TrimQueryTransformer;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static io.nebula.verification.CancellationResourceProbeTest.Cancellation;
import static io.nebula.verification.CancellationResourceProbeTest.Scope;

/** F0 受控取证签名；复用现有 RRF，不是生产 RAG 实现或新的 Agent 循环。 */
final class ControlledRagProbe {
    enum Operator { EQ, IN }
    enum ValueType { STRING, BOOLEAN, NUMBER }
    enum Status { OK, EMPTY, SCOPE_REJECTED, TIMED_OUT, FAILED, CANCELLED }
    enum ScopeCheck { ACCEPTED, REJECTED }

    record Capability(String key, Operator operator, ValueType valueType) {
        Capability {
            if (key == null || key.isBlank()) throw new IllegalArgumentException("INVALID_SCOPE_KEY");
            Objects.requireNonNull(operator);
            Objects.requireNonNull(valueType);
        }
    }

    /** values 是 AND 条件的单个 EQ 值或同类型 IN 集合，不做 String.valueOf 降级。 */
    record Constraint(Capability capability, List<Object> values) {
        Constraint {
            Objects.requireNonNull(capability);
            values = List.copyOf(values);
            if (values.isEmpty() || values.size() > 100
                    || (capability.operator() == Operator.EQ && values.size() != 1)) {
                throw new IllegalArgumentException("INVALID_SCOPE_VALUES");
            }
            for (Object value : values) {
                boolean valid = switch (capability.valueType()) {
                    case STRING -> value instanceof String text && !text.isBlank() && text.length() <= 256;
                    case BOOLEAN -> value instanceof Boolean;
                    case NUMBER -> value instanceof BigDecimal;
                };
                if (!valid) throw new IllegalArgumentException("INVALID_SCOPE_TYPE");
            }
        }
    }

    @FunctionalInterface
    interface ControlledRetriever {
        List<RetrievalResult> retrieve(QueryVariant query, int topK, List<Constraint> scope,
                                       AttemptContext context) throws Exception;
    }

    record Binding(String id, Set<Capability> capabilities, double weight, long timeoutMillis,
                   ControlledRetriever retriever) {
        Binding {
            if (id == null || id.isBlank() || !Double.isFinite(weight) || weight <= 0
                    || timeoutMillis < 1 || timeoutMillis > 60_000) {
                throw new IllegalArgumentException("INVALID_RAG_BINDING");
            }
            capabilities = Set.copyOf(capabilities);
            Objects.requireNonNull(retriever);
        }
    }

    /** 由 Agent 适配器传入同一许可的 remoteAttempt，不依赖 Agent 包或业务身份。 */
    record Context(long deadlineNanos, LongSupplier clock, Cancellation cancellation,
                   Scope resources, Runnable remoteAttempt) {
        Context {
            Objects.requireNonNull(clock);
            Objects.requireNonNull(cancellation);
            Objects.requireNonNull(resources);
            Objects.requireNonNull(remoteAttempt);
        }
    }

    static final class AttemptContext {
        private final Context parent;
        private final Cancellation local;
        private final long deadline;
        private final AtomicInteger attempts = new AtomicInteger();

        AttemptContext(Context parent, Cancellation local, long deadline) {
            this.parent = parent;
            this.local = local;
            this.deadline = deadline;
        }

        long remainingNanos() { return Math.max(0, deadline - parent.clock().getAsLong()); }

        Cancellation.Registration onCancel(Runnable closeResource) { return local.register(closeResource); }

        /** 每次嵌入、搜索等实际远端尝试紧邻发送处调用；不是每个 Retriever 只计一次。 */
        void beforeRemote() throws TimeoutException, InterruptedException {
            check(parent, local, deadline);
            parent.remoteAttempt().run();
            attempts.incrementAndGet();
        }
    }

    record Trace(String retrieverId, String variantId, Status status, ScopeCheck scopeCheck,
                 boolean dispatched, int attempts, int returnedCount, long elapsedMs, String errorCode) { }
    record Route(List<RetrievalResult> records, Trace trace) {
        Route { records = List.copyOf(records); }
    }
    record Result(List<RetrievalResult> references, List<Route> routes) {
        Result {
            references = List.copyOf(references);
            routes = List.copyOf(routes);
        }
        List<Trace> traces() { return routes.stream().map(Route::trace).toList(); }
    }

    private final List<Binding> bindings;

    ControlledRagProbe(List<Binding> bindings) {
        this.bindings = List.copyOf(bindings);
        Set<String> ids = new HashSet<>();
        if (bindings.isEmpty() || bindings.size() > 16) throw new IllegalArgumentException("INVALID_SOURCE_COUNT");
        for (Binding binding : this.bindings) {
            if (!ids.add(binding.id())) throw new IllegalArgumentException("DUPLICATE_SOURCE");
        }
    }

    Result retrieve(String query, int topK, List<Constraint> requiredScope, Context context) {
        if (query == null || query.isBlank() || query.length() > 4_000 || topK < 1 || topK > 100) {
            throw new IllegalArgumentException("INVALID_RAG_QUERY");
        }
        List<Constraint> frozenScope = List.copyOf(requiredScope);
        if (frozenScope.isEmpty() || frozenScope.size() > 32) throw new IllegalArgumentException("INVALID_SCOPE");
        Objects.requireNonNull(context);

        // 全来源预检先于改写和任何任务提交；后续路径仅使用此不可变准入结果。
        List<Boolean> eligible = bindings.stream().map(binding -> frozenScope.stream()
                .allMatch(constraint -> binding.capabilities().contains(constraint.capability()))).toList();
        QueryVariant variant = eligible.contains(true)
                ? new TrimQueryTransformer().transform(query).getFirst() : null;
        List<Route> routes = new ArrayList<>();
        List<List<RetrievalResult>> successes = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        for (int index = 0; index < bindings.size(); index++) {
            Binding binding = bindings.get(index);
            if (!eligible.get(index)) {
                routes.add(new Route(List.of(), new Trace(binding.id(), "v0", Status.SCOPE_REJECTED, ScopeCheck.REJECTED,
                        false, 0, 0, 0, "SCOPE_UNSUPPORTED")));
                continue;
            }
            Route result = invoke(binding, variant, topK, frozenScope, context);
            routes.add(result);
            if (result.trace().status() == Status.OK || result.trace().status() == Status.EMPTY) {
                successes.add(result.records());
                weights.add(binding.weight() * variant.getWeight());
            }
        }
        // 不对失败来源自动重试，也不退回旧 HybridRetrievalEngine 的无约束 fallback。
        // 同时保留融合前各路记录，应用可检查同一 ID 的版本/内容冲突；RRF 排名不裁定事实权威。
        return new Result(new RrfFusionStrategy().fuse(successes, weights, topK), routes);
    }

    private Route invoke(Binding binding, QueryVariant variant, int topK,
                                List<Constraint> requiredScope, Context context) {
        long started = context.clock().getAsLong();
        long sourceLimit = Math.min(binding.timeoutMillis() * 1_000_000L,
                Math.max(0, context.deadlineNanos() - started));
        long deadline = started + sourceLimit;
        var attempts = new AtomicInteger();
        // 包装的是计量回调，不复制预算；资源与截止来自同一调用上下文。
        Context counted = new Context(deadline, context.clock(), context.cancellation(), context.resources(), () -> {
            context.remoteAttempt().run();
            attempts.incrementAndGet();
        });
        try {
            List<RetrievalResult> records = context.resources().call(context.cancellation(), deadline, local -> {
                var call = new AttemptContext(counted, local, deadline);
                List<RetrievalResult> result = binding.retriever().retrieve(variant, topK, requiredScope, call);
                check(counted, local, deadline);
                if (call.attempts.get() == 0) throw new IllegalStateException("UNMETERED_SOURCE");
                return validateRecords(result, topK);
            });
            return outcome(binding.id(), records.isEmpty() ? Status.EMPTY : Status.OK, records,
                    started, context, attempts.get(), null);
        } catch (TimeoutException timedOut) {
            return outcome(binding.id(), Status.TIMED_OUT, List.of(), started, context, attempts.get(), "DEADLINE");
        } catch (CancellationException cancelled) {
            return outcome(binding.id(), Status.CANCELLED, List.of(), started, context, attempts.get(), "CANCELLED");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return outcome(binding.id(), Status.CANCELLED, List.of(), started, context, attempts.get(), "INTERRUPTED");
        } catch (RejectedExecutionException rejected) {
            return outcome(binding.id(), Status.FAILED, List.of(), started, context, attempts.get(), "RESOURCE_REJECTED");
        } catch (Exception failure) {
            String code = knownFailure(failure);
            Status status = "DEADLINE".equals(code) ? Status.TIMED_OUT
                    : "CANCELLED".equals(code) ? Status.CANCELLED : Status.FAILED;
            return outcome(binding.id(), status, List.of(), started, context, attempts.get(), code);
        }
    }

    private static List<RetrievalResult> validateRecords(List<RetrievalResult> records, int topK) {
        if (records == null || records.size() > topK) throw new IllegalStateException("INVALID_SOURCE_RESULT");
        Set<String> ids = new HashSet<>();
        for (RetrievalResult record : records) {
            if (record == null || record.getId() == null || record.getId().isBlank()
                    || record.getContent() == null || record.getContent().isBlank() || !ids.add(record.getId())) {
                throw new IllegalStateException("INVALID_SOURCE_RESULT");
            }
        }
        return List.copyOf(records);
    }

    private static Route outcome(String id, Status status, List<RetrievalResult> records, long started,
                                         Context context, int attempts, String errorCode) {
        return new Route(records, new Trace(id, "v0", status, ScopeCheck.ACCEPTED, attempts > 0,
                attempts, records.size(), Math.max(0, context.clock().getAsLong() - started) / 1_000_000L, errorCode));
    }

    private static String knownFailure(Exception failure) {
        Set<String> known = Set.of("REMOTE_LIMIT", "TOOL_PLAN_EXHAUSTED", "PERMIT_CLOSED", "DEADLINE",
                "CANCELLED", "UNMETERED_SOURCE", "INVALID_SOURCE_RESULT");
        return failure instanceof IllegalStateException && failure.getMessage() != null && known.contains(failure.getMessage())
                ? failure.getMessage() : "SOURCE_FAILURE";
    }

    private static void check(Context context, Cancellation local, long deadline)
            throws TimeoutException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (context.cancellation().cancelled || local.cancelled) throw new CancellationException();
        if (context.clock().getAsLong() >= deadline) throw new TimeoutException();
    }
}
