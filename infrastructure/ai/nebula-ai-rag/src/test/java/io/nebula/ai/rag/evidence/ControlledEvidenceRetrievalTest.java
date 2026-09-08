package io.nebula.ai.rag.evidence;

import io.nebula.ai.rag.config.RagProperties;
import io.nebula.ai.rag.fusion.FusionStrategy;
import io.nebula.ai.rag.fusion.RrfFusionStrategy;
import io.nebula.ai.rag.guard.RetrievedContentSanitizer;
import io.nebula.ai.rag.metrics.RagMetrics;
import io.nebula.ai.rag.pipeline.*;
import io.nebula.ai.rag.rerank.Reranker;
import io.nebula.ai.rag.retriever.RetrievalResult;
import io.nebula.ai.rag.retriever.Retriever;
import io.nebula.ai.rag.transform.QueryTransformer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static io.nebula.ai.rag.evidence.RagScope.*;
import static io.nebula.ai.rag.evidence.RetrievalTrace.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 直接测试正式入口和真实 RRF；直接执行的资源替身只用于确定性业务逻辑，线程约束由 Spring 桥接测试覆盖。 */
class ControlledEvidenceRetrievalTest {
    static final Capability PUBLIC = new Capability("visibility", Operator.EQ, ValueType.STRING);
    static final List<Constraint> SCOPE = List.of(new Constraint(PUBLIC, List.of("PUBLIC")));

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    void everySourceCapabilityCombinationRetainsRoutesAndUsesActualRrf(int mask) {
        var h = new Harness();
        var sources = new ArrayList<RagSourceBinding>();
        for (int i = 0; i < 3; i++) {
            String id = List.of("vector", "keyword", "graph").get(i);
            boolean allowed = (mask & 1 << i) != 0;
            sources.add(binding(id, allowed ? Set.of(PUBLIC) : Set.of(), (q, k, s, c) -> {
                assertThat(q.getText()).isEqualTo("radar");
                assertThat(s).isEqualTo(SCOPE);
                assertThat(k).isEqualTo(2);
                c.beforeRemote();
                return List.of(hit("same", id));
            }));
        }
        var result = h.query(sources);
        assertThat(result.routes()).hasSize(3);
        int n = Integer.bitCount(mask);
        assertThat(h.remote).hasValue(n);
        assertThat(result.traces().stream().filter(t -> t.status() == OK).count()).isEqualTo(n);
        assertThat(result.traces().stream().filter(t -> t.status() == SCOPE_REJECTED))
                .allSatisfy(t -> { assertThat(t.dispatched()).isFalse(); assertThat(t.attempts()).isZero(); });
        if (n == 0) {
            assertThat(result.references()).isEmpty();
            assertThat(h.submissions).hasValue(0);
        } else {
            assertThat(result.references()).hasSize(1);
            assertThat(result.references().getFirst().score()).isCloseTo(n / 61.0, org.assertj.core.data.Offset.offset(1e-12));
            assertThat(result.routes().stream().mapToInt(r -> r.records().size()).sum()).isEqualTo(n);
        }
    }

    @Test void rejectedSourceNeverBecomesFallbackWhenEligibleSourceFails() {
        var h = new Harness();
        var denied = binding("denied", Set.of(), (q, k, s, c) -> { throw new AssertionError("不得分发"); });
        var failed = binding("failed", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); throw new IllegalStateException("secret-response-body");
        });
        var result = h.query(List.of(denied, failed));
        assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(SCOPE_REJECTED, FAILED);
        assertThat(result.traces().getLast().errorCode()).isEqualTo("SOURCE_FAILURE");
        assertThat(h.remote).hasValue(1); assertThat(h.submissions).hasValue(1);
        assertThat(result.references()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "null-row", "missing-id", "duplicate", "too-many", "unmetered", "nan"})
    void malformedOrUnmeteredSourceIsNotAnEmptySuccess(String kind) {
        var h = new Harness();
        var result = h.query(List.of(binding("invalid", Set.of(PUBLIC), (q, k, s, c) -> {
            if (!kind.equals("unmetered")) c.beforeRemote();
            return switch (kind) {
                case "null" -> null;
                case "null-row" -> Arrays.asList((RetrievalResult) null);
                case "missing-id" -> List.of(hit(null, "vector"));
                case "duplicate" -> List.of(hit("same", "vector"), hit("same", "vector"));
                case "too-many" -> List.of(hit("1", "vector"), hit("2", "vector"), hit("3", "vector"));
                case "nan" -> List.of(RetrievalResult.builder().id("id").content("text").score(Double.NaN).build());
                default -> List.of();
            };
        })));
        assertThat(result.traces().getFirst().status()).isEqualTo(FAILED);
        assertThat(result.traces().getFirst().errorCode())
                .isEqualTo(kind.equals("unmetered") ? "UNMETERED_SOURCE" : "INVALID_SOURCE_RESULT");
        assertThat(result.references()).isEmpty();
    }

    @Test void sourceEmptyAndSourceFailureRemainDistinct() {
        var h = new Harness();
        var result = h.query(List.of(binding("empty", Set.of(PUBLIC), (q, k, s, c) -> { c.beforeRemote(); return List.of(); }),
                binding("failure", Set.of(PUBLIC), (q, k, s, c) -> { c.beforeRemote(); throw new RuntimeException(); })));
        assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(EMPTY, FAILED);
        assertThat(result.traces()).extracting(RetrievalTrace::returnedCount).containsExactly(0, -1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancelled", "deadline", "interrupted"})
    void stoppedBeforeDispatchDoesNotUseResources(String cause) {
        var h = new Harness();
        if (cause.equals("cancelled")) h.cancellation.cancel();
        if (cause.equals("deadline")) h.clock.set(5_000_000_000L);
        if (cause.equals("interrupted")) Thread.currentThread().interrupt();
        try {
            var result = h.query(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
                throw new AssertionError("不得执行");
            })));
            assertThat(result.traces().getFirst().status()).isEqualTo(cause.equals("deadline") ? TIMED_OUT : CANCELLED);
            assertThat(h.submissions).hasValue(0); assertThat(h.remote).hasValue(0);
            assertThat(Thread.currentThread().isInterrupted()).isEqualTo(cause.equals("interrupted"));
        } finally { Thread.interrupted(); }
    }

    @Test void absoluteDeadlineIsNotResetForTheNextSource() {
        var h = new Harness();
        var result = h.query(List.of(binding("late", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); h.clock.set(5_000_000_000L); return List.of(hit("late", "vector"));
        }), binding("next", Set.of(PUBLIC), (q, k, s, c) -> { throw new AssertionError("总截止已到"); })));
        assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(TIMED_OUT, TIMED_OUT);
        assertThat(h.submissions).hasValue(1); assertThat(h.remote).hasValue(1);
        assertThat(result.references()).isEmpty();
    }

    @Test void sourceLocalDeadlineDoesNotCancelHealthySibling() {
        var h = new Harness();
        var result = h.query(List.of(binding("late", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); h.clock.set(2_000_000_000L); return List.of(hit("late", "vector"));
        }), binding("next", Set.of(PUBLIC), (q, k, s, c) -> { c.beforeRemote(); return List.of(hit("next", "keyword")); })));
        assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(TIMED_OUT, OK);
        assertThat(result.references()).extracting(RagEvidence::id).containsExactly("next");
        assertThat(h.cancellation.isCancelled()).isFalse();
    }

    @Test void fusionFailurePreservesUnmodifiedRoutesAndNeverReadsSourcesAgain() {
        var h = new Harness();
        FusionStrategy broken = (inputs, weights, topK) -> {
            inputs.getFirst().getFirst().setContent("mutated");
            throw new IllegalStateException("sensitive");
        };
        var engine = new HybridRetrievalEngine(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); return List.of(hit("id", "vector"));
        })), broken);
        var result = engine.retrieveEvidence(new RagEvidenceQuery("radar", 2), h.context());
        assertThat(result.fusionErrorCode()).isEqualTo("FUSION_FAILURE");
        assertThat(result.routes().getFirst().records().getFirst().content()).isEqualTo("source excerpt");
        assertThat(h.remote).hasValue(1); assertThat(result.references()).isEmpty();
    }

    @Test void inventedFusionReferenceIsRejected() {
        var h = new Harness();
        var engine = new HybridRetrievalEngine(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); return List.of(hit("id", "vector"));
        })), (inputs, weights, k) -> List.of(hit("invented", "hybrid")));
        var result = engine.retrieveEvidence(new RagEvidenceQuery("radar", 2), h.context());
        assertThat(result.fusionErrorCode()).isEqualTo("INVALID_FUSION_RESULT");
        assertThat(result.references()).isEmpty(); assertThat(result.routes().getFirst().records()).hasSize(1);
    }

    @Test void fusionCannotTurnSuccessfulSourceRecordsIntoAnEmptySuccess() {
        var h = new Harness();
        var engine = new HybridRetrievalEngine(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); return List.of(hit("id", "vector"));
        })), (inputs, weights, k) -> List.of());
        var result = engine.retrieveEvidence(new RagEvidenceQuery("radar", 2), h.context());
        assertThat(result.fusionErrorCode()).isEqualTo("INVALID_FUSION_RESULT");
        assertThat(result.traces().getFirst().status()).isEqualTo(OK);
        assertThat(result.routes().getFirst().records()).hasSize(1);
    }

    @Test void deadlineDuringFusionPreservesRoutesButRejectsLateFusedReferences() {
        var h = new Harness();
        var engine = new HybridRetrievalEngine(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); return List.of(hit("id", "vector"));
        })), (inputs, weights, k) -> {
            h.clock.set(5_000_000_000L); return new RrfFusionStrategy().fuse(inputs, weights, k);
        });
        var result = engine.retrieveEvidence(new RagEvidenceQuery("radar", 2), h.context());
        assertThat(result.fusionErrorCode()).isEqualTo("DEADLINE");
        assertThat(result.references()).isEmpty(); assertThat(result.routes().getFirst().records()).hasSize(1);
    }

    @Test void legacyImplementationsDoNotClaimControlledSupportOrFallBack() {
        var oldSource = mock(Retriever.class);
        var oldEngine = new HybridRetrievalEngine(List.of(oldSource), new RrfFusionStrategy(), 2, 100);
        var h = new Harness();
        assertThatThrownBy(() -> oldEngine.retrieveEvidence(new RagEvidenceQuery("radar", 1), h.context()))
                .hasMessage("CONTROLLED_RETRIEVAL_UNSUPPORTED");
        RagPipeline legacy = query -> { throw new AssertionError("不得委托旧 query"); };
        assertThatThrownBy(() -> legacy.retrieveEvidence(new RagEvidenceQuery("radar", 1), h.context()))
                .hasMessage("CONTROLLED_RETRIEVAL_UNSUPPORTED");
        verifyNoInteractions(oldSource);
    }

    @Test void controlledPipelineBypassesAllLegacyCollaborators() {
        var h = new Harness();
        var engine = new HybridRetrievalEngine(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); return List.of(hit("id", "vector"));
        })), new RrfFusionStrategy());
        var rerank = mock(Reranker.class); var assemble = mock(ContextAssembler.class);
        var prompt = mock(RagPromptRenderer.class); var generate = mock(AnswerGenerator.class);
        var transform = mock(QueryTransformer.class); var sanitizer = mock(RetrievedContentSanitizer.class);
        var citations = mock(CitationPostProcessor.class); var streaming = mock(StreamingAnswerGenerator.class);
        var metrics = mock(RagMetrics.class);
        var pipeline = new DefaultRagPipeline(engine, rerank, assemble, prompt, generate, new RagProperties(),
                transform, sanitizer, citations, streaming, metrics);
        assertThat(pipeline.retrieveEvidence(new RagEvidenceQuery("radar", 1), h.context()).references()).hasSize(1);
        verifyNoInteractions(rerank, assemble, prompt, generate, transform, sanitizer, citations, streaming, metrics);
        assertThatThrownBy(() -> engine.retrieve("radar", 1, Map.of())).hasMessage("LEGACY_RETRIEVAL_UNBOUND");
    }

    static RagSourceBinding binding(String id, Set<Capability> capabilities, RagSourceBinding.Retriever retriever) {
        return new RagSourceBinding(id, capabilities, 1, 2_000, 16_384, Set.of("version", "details"), retriever);
    }
    static RetrievalResult hit(String id, String source) {
        return RetrievalResult.builder().id(id).content("source excerpt").source(source).score(1)
                .metadata(Map.of("version", "v1")).build();
    }

    static final class Harness {
        final AtomicInteger remote = new AtomicInteger();
        final AtomicInteger submissions = new AtomicInteger();
        final AtomicLong clock = new AtomicLong();
        final TestCancellation cancellation = new TestCancellation();
        RagResultLimits limits = new RagResultLimits(16_384, 65_536);
        List<Constraint> scope = SCOPE;
        RagExecutionContext context() {
            return new RagExecutionContext(5_000_000_000L, clock::get, cancellation, new RagCallScope() {
                @Override public <T> T call(RagCancellation parent, long deadline, Call<T> action) throws Exception {
                    submissions.incrementAndGet(); return action.execute(parent);
                }
            }, scope, remote::incrementAndGet, limits);
        }
        RagEvidenceResult query(List<RagSourceBinding> sources) {
            return new HybridRetrievalEngine(sources, new RrfFusionStrategy())
                    .retrieveEvidence(new RagEvidenceQuery("  radar  ", 2), context());
        }
    }

    static final class TestCancellation implements RagCancellation {
        boolean cancelled;
        final List<Runnable> callbacks = new ArrayList<>();
        @Override public boolean isCancelled() { return cancelled; }
        @Override public Registration onCancel(Runnable action) {
            if (cancelled) action.run(); else callbacks.add(action);
            return () -> callbacks.remove(action);
        }
        void cancel() {
            cancelled = true; List.copyOf(callbacks).forEach(Runnable::run); callbacks.clear();
        }
    }
}
