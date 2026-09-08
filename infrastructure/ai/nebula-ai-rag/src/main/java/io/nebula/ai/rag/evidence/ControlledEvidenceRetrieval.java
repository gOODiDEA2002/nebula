package io.nebula.ai.rag.evidence;

import io.nebula.ai.rag.fusion.FusionStrategy;
import io.nebula.ai.rag.retriever.RetrievalResult;
import io.nebula.ai.rag.transform.QueryVariant;
import io.nebula.ai.rag.transform.TrimQueryTransformer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static io.nebula.ai.rag.evidence.RetrievalTrace.ScopeCheck;
import static io.nebula.ai.rag.evidence.RetrievalTrace.Status;

/** HybridRetrievalEngine 的受控取证实现；不调用旧入口或复制融合算法。 */
public final class ControlledEvidenceRetrieval {
    private static final int TRACE_RESERVE_BYTES = 8_192;
    private static final Set<String> SAFE_ERRORS = Set.of("REMOTE_LIMIT", "TOOL_PLAN_EXHAUSTED", "PERMIT_CLOSED",
            "DEADLINE", "CANCELLED", "UNMETERED_SOURCE", "INVALID_SOURCE_RESULT", "RESULT_LIMIT", "RESPONSE_LIMIT");
    private final List<RagSourceBinding> bindings;
    private final FusionStrategy fusion;

    public ControlledEvidenceRetrieval(List<RagSourceBinding> bindings, FusionStrategy fusion) {
        this.bindings = List.copyOf(bindings);
        this.fusion = Objects.requireNonNull(fusion);
        if (this.bindings.isEmpty() || this.bindings.size() > 16) throw new IllegalArgumentException("INVALID_SOURCE_COUNT");
        var ids = new HashSet<String>();
        for (var binding : this.bindings) {
            if (!ids.add(binding.id())) throw new IllegalArgumentException("DUPLICATE_SOURCE");
        }
    }

    public RagEvidenceResult retrieve(RagEvidenceQuery query, RagExecutionContext context) {
        Objects.requireNonNull(query);
        Objects.requireNonNull(context);
        // 全目录预检先于 Trim、资源提交、嵌入与来源调用。
        List<Boolean> eligible = bindings.stream().map(binding -> context.requiredScope().stream()
                .allMatch(constraint -> binding.capabilities().contains(constraint.capability()))).toList();
        QueryVariant variant = eligible.contains(true) ? new TrimQueryTransformer().transform(query.text()).getFirst() : null;
        var routes = new ArrayList<RagEvidenceRoute>();
        var weights = new ArrayList<Double>();
        int retainedBytes = 0;
        // 为融合后的引用镜像和所有来源状态预留空间；不足时显式失败，不截掉主体。
        int materialBudget = (context.limits().resultBytes() - TRACE_RESERVE_BYTES) / 2;
        for (int i = 0; i < bindings.size(); i++) {
            RagSourceBinding binding = bindings.get(i);
            RagEvidenceRoute route;
            if (!eligible.get(i)) {
                route = new RagEvidenceRoute(List.of(), new RetrievalTrace(binding.id(), "v0", Status.SCOPE_REJECTED,
                        ScopeCheck.REJECTED, false, 0, -1, 0, 0, "SCOPE_UNSUPPORTED"));
            } else {
                int limit = Math.min(context.limits().sourceBytes(), materialBudget - retainedBytes);
                route = invoke(binding, variant, query.topK(), context, limit);
            }
            routes.add(route);
            weights.add(binding.weight());
            retainedBytes += EvidenceValues.bytes(route.records());
        }
        return fuse(query, context, routes, weights);
    }

    private RagEvidenceRoute invoke(RagSourceBinding binding, QueryVariant variant, int topK,
                                     RagExecutionContext context, int limit) {
        long started = context.nanoClock().getAsLong();
        long remaining = Math.max(0, context.deadlineNanos() - started);
        long deadline = started + Math.min(binding.timeoutMillis() * 1_000_000, remaining);
        var attempts = new AtomicInteger();
        var returned = new AtomicInteger(-1);
        try {
            requireActive(context, context.cancellation(), deadline);
            if (limit < 2) throw new IllegalStateException("RESULT_LIMIT");
            List<RagEvidence> records = context.resources().call(context.cancellation(), deadline, local -> {
                var call = new RagAttemptContext(context, local, deadline, binding.maxResponseBytes(), attempts);
                call.requireActive();
                List<RetrievalResult> raw = binding.retriever().retrieve(variant, topK, context.requiredScope(), call);
                if (raw != null) returned.set(raw.size());
                call.requireActive();
                if (attempts.get() == 0) throw new IllegalStateException("UNMETERED_SOURCE");
                List<RagEvidence> frozen = freezeRecords(raw, topK, binding.metadataKeys(), limit);
                call.requireActive();
                return frozen;
            });
            requireActive(context, context.cancellation(), deadline);
            return outcome(binding.id(), records.isEmpty() ? Status.EMPTY : Status.OK, records,
                    context, started, attempts.get(), returned.get(), null);
        } catch (Exception failure) {
            String code = errorCode(failure);
            Status status = "DEADLINE".equals(code) ? Status.TIMED_OUT
                    : Set.of("CANCELLED", "INTERRUPTED").contains(code) ? Status.CANCELLED : Status.FAILED;
            return outcome(binding.id(), status, List.of(), context, started, attempts.get(), returned.get(), code);
        }
    }

    private RagEvidenceResult fuse(RagEvidenceQuery query, RagExecutionContext context,
                                    List<RagEvidenceRoute> routes, List<Double> weights) {
        var inputs = new ArrayList<List<RetrievalResult>>();
        var inputWeights = new ArrayList<Double>();
        for (int i = 0; i < routes.size(); i++) {
            if (routes.get(i).records().isEmpty()) continue;
            inputs.add(routes.get(i).records().stream().map(record -> RetrievalResult.builder()
                    .id(record.id()).content(record.content()).metadata(record.metadata())
                    .score(record.score()).source(record.source()).build()).toList());
            inputWeights.add(weights.get(i));
        }
        if (inputs.isEmpty()) return new RagEvidenceResult(List.of(), routes, null);
        try {
            requireActive(context, context.cancellation(), context.deadlineNanos());
            List<RagEvidence> references = context.resources().call(context.cancellation(), context.deadlineNanos(), local -> {
                requireActive(context, local, context.deadlineNanos());
                List<RetrievalResult> raw = fusion.fuse(inputs, inputWeights, query.topK());
                Set<String> keys = new HashSet<>();
                routes.forEach(route -> route.records().forEach(record -> keys.addAll(record.metadata().keySet())));
                List<RagEvidence> frozen = freezeRecords(raw, query.topK(), keys, context.limits().resultBytes());
                if (frozen.isEmpty()) throw new IllegalStateException("INVALID_FUSION_RESULT");
                for (var ref : frozen) {
                    boolean present = routes.stream().flatMap(route -> route.records().stream()).anyMatch(original ->
                            ref.id().equals(original.id()) && ref.content().equals(original.content())
                                    && ref.metadata().equals(original.metadata()));
                    if (!present) throw new IllegalStateException("INVALID_FUSION_RESULT");
                }
                requireActive(context, local, context.deadlineNanos());
                return frozen;
            });
            requireActive(context, context.cancellation(), context.deadlineNanos());
            var result = new RagEvidenceResult(references, routes, null);
            return EvidenceValues.bytes(result) <= context.limits().resultBytes() ? result
                    : new RagEvidenceResult(List.of(), routes, "RESULT_LIMIT");
        } catch (Exception failure) {
            String error = errorCode(failure);
            String fusionError = Set.of("DEADLINE", "CANCELLED", "RESULT_LIMIT").contains(error) ? error
                    : "INTERRUPTED".equals(error) ? "CANCELLED"
                    : "INVALID_FUSION_RESULT".equals(failure.getMessage()) ? "INVALID_FUSION_RESULT" : "FUSION_FAILURE";
            return new RagEvidenceResult(List.of(), routes, fusionError);
        }
    }

    private static List<RagEvidence> freezeRecords(List<RetrievalResult> raw, int topK, Set<String> keys, int limit) {
        if (raw == null || raw.size() > topK) throw new IllegalStateException("INVALID_SOURCE_RESULT");
        var ids = new HashSet<String>();
        var records = new ArrayList<RagEvidence>();
        int bytes = 2;
        for (var row : raw) {
            if (row == null || !ids.add(row.getId())) throw new IllegalStateException("INVALID_SOURCE_RESULT");
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (row.getMetadata() != null) {
                // 只读取已登记的顶层键，未知字段甚至不进入冻结器或日志。
                for (String key : keys) {
                    if (row.getMetadata().containsKey(key)) metadata.put(key, row.getMetadata().get(key));
                }
            }
            var record = new RagEvidence(row.getId(), row.getContent(), metadata, row.getScore(), row.getSource());
            bytes += EvidenceValues.bytes(record) + (records.isEmpty() ? 0 : 1);
            if (bytes > limit) throw new IllegalStateException("RESULT_LIMIT");
            records.add(record);
        }
        return List.copyOf(records);
    }

    private static RagEvidenceRoute outcome(String id, Status status, List<RagEvidence> records,
                                            RagExecutionContext context, long started, int attempts, int returned, String error) {
        return new RagEvidenceRoute(records, new RetrievalTrace(id, "v0", status, ScopeCheck.ACCEPTED,
                attempts > 0, attempts, returned, records.size(),
                Math.max(0, context.nanoClock().getAsLong() - started) / 1_000_000, error));
    }

    private static String errorCode(Exception error) {
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return "INTERRUPTED";
        }
        if (error instanceof TimeoutException) return "DEADLINE";
        if (error instanceof CancellationException) return "CANCELLED";
        if (error instanceof RejectedExecutionException) return "RESOURCE_REJECTED";
        return error.getMessage() != null && SAFE_ERRORS.contains(error.getMessage()) ? error.getMessage() : "SOURCE_FAILURE";
    }

    private static void requireActive(RagExecutionContext context, RagCancellation local, long deadline)
            throws InterruptedException, TimeoutException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (context.cancellation().isCancelled() || local.isCancelled()) throw new CancellationException();
        if (deadline - context.nanoClock().getAsLong() <= 0) throw new TimeoutException();
    }
}
