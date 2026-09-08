package io.nebula.ai.rag.evidence;

import io.nebula.ai.rag.fusion.RrfFusionStrategy;
import io.nebula.ai.rag.pipeline.HybridRetrievalEngine;
import io.nebula.ai.rag.retriever.RetrievalResult;
import io.nebula.ai.rag.retriever.Retriever;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static io.nebula.ai.rag.evidence.RagScope.Capability;
import static io.nebula.ai.rag.evidence.RagScope.Constraint;
import static io.nebula.ai.rag.evidence.RagScope.Operator;
import static io.nebula.ai.rag.evidence.RagScope.ValueType;
import static io.nebula.ai.rag.evidence.RetrievalTrace.ScopeCheck;
import static io.nebula.ai.rag.evidence.RetrievalTrace.Status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 全部启用来源 x 全部失败种类的笛卡尔积，以及必需范围变体 x 来源能力声明的组合。
 * 任何一路失败都不得被其余路的命中抹成空成功；范围拒绝在分发前发生且调用数为零。
 */
class ControlledRetrievalFailureMatrixTest {
    static final List<String> SOURCES = List.of("vector", "keyword", "graph");
    static final Capability PUBLIC = new Capability("visibility", Operator.EQ, ValueType.STRING);
    static final List<Constraint> SCOPE = List.of(new Constraint(PUBLIC, List.of("PUBLIC")));
    static final int TOP_K = 3;
    static final Set<String> ALLOWED_ERRORS = Set.of("SCOPE_UNSUPPORTED", "SOURCE_FAILURE", "DEADLINE", "CANCELLED",
            "UNMETERED_SOURCE", "INVALID_SOURCE_RESULT", "RESULT_LIMIT", "RESPONSE_LIMIT", "RESOURCE_REJECTED");

    /** 每种来源结局的期望 trace；attempts 为真实远端尝试数，returned 为来源返回数。 */
    enum Kind {
        OK(Status.OK, null, true, 1, 1),
        EMPTY(Status.EMPTY, null, true, 1, 0),
        SCOPE_REJECTED(Status.SCOPE_REJECTED, "SCOPE_UNSUPPORTED", false, 0, -1),
        SOURCE_FAILURE(Status.FAILED, "SOURCE_FAILURE", true, 1, -1),
        TIMED_OUT(Status.TIMED_OUT, "DEADLINE", true, 1, -1),
        CANCELLED(Status.CANCELLED, "CANCELLED", true, 1, -1),
        UNMETERED(Status.FAILED, "UNMETERED_SOURCE", true, 0, 1),
        INVALID_RESULT(Status.FAILED, "INVALID_SOURCE_RESULT", true, 1, TOP_K + 1),
        RESULT_LIMIT(Status.FAILED, "RESULT_LIMIT", true, 1, 1),
        RESPONSE_LIMIT(Status.FAILED, "RESPONSE_LIMIT", true, 1, -1),
        RESOURCE_REJECTED(Status.FAILED, "RESOURCE_REJECTED", true, 1, -1);

        final Status status;
        final String errorCode;
        final boolean eligible;
        final int attempts;
        final int returned;

        Kind(Status status, String errorCode, boolean eligible, int attempts, int returned) {
            this.status = status; this.errorCode = errorCode; this.eligible = eligible;
            this.attempts = attempts; this.returned = returned;
        }
        boolean success() { return this == OK || this == EMPTY; }
    }

    static Stream<Arguments> matrix() {
        var rows = new ArrayList<Arguments>();
        for (Kind vector : Kind.values()) for (Kind keyword : Kind.values()) for (Kind graph : Kind.values()) {
            rows.add(Arguments.of(vector, keyword, graph));
        }
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} / {1} / {2}")
    @MethodSource("matrix")
    void everyFailureCombinationKeepsEachRouteHonest(Kind vector, Kind keyword, Kind graph) {
        List<Kind> kinds = List.of(vector, keyword, graph);
        var h = new ControlledEvidenceRetrievalTest.Harness();
        var bindings = new ArrayList<RagSourceBinding>();
        for (int i = 0; i < SOURCES.size(); i++) bindings.add(binding(SOURCES.get(i), kinds.get(i)));

        RagEvidenceResult result = new HybridRetrievalEngine(bindings, new RrfFusionStrategy())
                .retrieveEvidence(new RagEvidenceQuery("  radar  ", TOP_K), h.context());

        assertThat(result.routes()).hasSize(SOURCES.size());
        var okIds = new HashSet<String>();
        for (int i = 0; i < SOURCES.size(); i++) {
            Kind kind = kinds.get(i);
            RetrievalTrace trace = result.traces().get(i);
            assertThat(trace.retrieverId()).isEqualTo(SOURCES.get(i));
            assertThat(trace.variantId()).isEqualTo("v0");
            assertThat(trace.status()).as(kind.name()).isEqualTo(kind.status);
            assertThat(trace.errorCode()).as(kind.name()).isEqualTo(kind.errorCode);
            assertThat(trace.scopeCheck()).isEqualTo(kind.eligible ? ScopeCheck.ACCEPTED : ScopeCheck.REJECTED);
            assertThat(trace.attempts()).isEqualTo(kind.attempts);
            assertThat(trace.dispatched()).isEqualTo(kind.attempts > 0);
            assertThat(trace.returnedCount()).isEqualTo(kind.returned);
            assertThat(trace.retainedCount()).isEqualTo(kind == Kind.OK ? 1 : 0);
            assertThat(result.routes().get(i).records()).hasSize(kind == Kind.OK ? 1 : 0);
            if (trace.errorCode() != null) {
                assertThat(ALLOWED_ERRORS).contains(trace.errorCode());
                assertThat(trace.errorCode()).doesNotContain("secret");
            }
            if (kind == Kind.OK) okIds.add(SOURCES.get(i));
        }
        // 远端尝试与资源提交只来自合格来源；被拒绝来源既不提交也不计量。
        assertThat(h.remote).hasValue(kinds.stream().mapToInt(k -> k.attempts).sum());
        assertThat(h.submissions).hasValue((int) kinds.stream().filter(k -> k.eligible).count() + (okIds.isEmpty() ? 0 : 1));
        // 融合只消费成功路；失败路不会因为兄弟路命中而消失，也不会伪装成空成功。
        assertThat(result.fusionErrorCode()).isNull();
        assertThat(result.references()).extracting(RagEvidence::id).containsExactlyInAnyOrderElementsOf(okIds);
        boolean anyFailure = kinds.stream().anyMatch(k -> !k.success());
        assertThat(result.traces().stream().anyMatch(t -> t.status() != Status.OK && t.status() != Status.EMPTY))
                .isEqualTo(anyFailure);
        assertThat(h.cancellation.isCancelled()).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    /** 来源能力声明相对必需范围的六种关系；只有完全覆盖或超集才合格。 */
    enum Declared { EXACT, SUPERSET, OTHER_OPERATOR, OTHER_VALUE_TYPE, OTHER_KEY, PARTIAL }

    static Stream<Arguments> scopeVariants() {
        Map<String, List<Constraint>> variants = Map.of(
                "eq-string", List.of(new Constraint(new Capability("visibility", Operator.EQ, ValueType.STRING), List.of("PUBLIC"))),
                "in-string", List.of(new Constraint(new Capability("region", Operator.IN, ValueType.STRING), List.of("CN", "US"))),
                "eq-boolean", List.of(new Constraint(new Capability("verified", Operator.EQ, ValueType.BOOLEAN), List.of(true))),
                "eq-number", List.of(new Constraint(new Capability("tier", Operator.EQ, ValueType.NUMBER), List.of(new BigDecimal("2")))),
                "in-number", List.of(new Constraint(new Capability("year", Operator.IN, ValueType.NUMBER),
                        List.of(new BigDecimal("2025"), new BigDecimal("2026")))),
                "compound", List.of(
                        new Constraint(new Capability("visibility", Operator.EQ, ValueType.STRING), List.of("PUBLIC")),
                        new Constraint(new Capability("year", Operator.IN, ValueType.NUMBER), List.of(new BigDecimal("2026")))));
        var rows = new ArrayList<Arguments>();
        variants.keySet().stream().sorted().forEach(name -> {
            for (Declared declared : Declared.values()) rows.add(Arguments.of(name, variants.get(name), declared));
        });
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} / {2}")
    @MethodSource("scopeVariants")
    void scopeVariantIsMatchedExactlyAndRejectedBeforeAnyDispatch(String name, List<Constraint> scope, Declared declared) {
        var h = new ControlledEvidenceRetrievalTest.Harness();
        h.scope = scope;
        var seen = new ArrayList<List<Constraint>>();
        var binding = new RagSourceBinding("source", declare(scope, declared), 1, 2_000, 16_384, Set.of("version"),
                (q, k, s, c) -> { seen.add(s); c.beforeRemote(); return List.of(hit("id", "source excerpt")); });

        RagEvidenceResult result = new HybridRetrievalEngine(List.of(binding), new RrfFusionStrategy())
                .retrieveEvidence(new RagEvidenceQuery("radar", TOP_K), h.context());

        boolean eligible = declared == Declared.EXACT || declared == Declared.SUPERSET;
        RetrievalTrace trace = result.traces().getFirst();
        if (eligible) {
            assertThat(trace.status()).isEqualTo(Status.OK);
            assertThat(result.references()).extracting(RagEvidence::id).containsExactly("id");
            assertThat(seen).containsExactly(scope);
            // 值保持原始类型，不做字符串化降级。
            for (int i = 0; i < scope.size(); i++) {
                for (int j = 0; j < scope.get(i).values().size(); j++) {
                    assertThat(seen.getFirst().get(i).values().get(j)).isSameAs(scope.get(i).values().get(j));
                }
            }
            assertThat(h.remote).hasValue(1);
        } else {
            assertThat(trace.status()).isEqualTo(Status.SCOPE_REJECTED);
            assertThat(trace.errorCode()).isEqualTo("SCOPE_UNSUPPORTED");
            assertThat(trace.dispatched()).isFalse();
            assertThat(seen).isEmpty();
            assertThat(result.references()).isEmpty();
            assertThat(h.remote).hasValue(0);
            assertThat(h.submissions).hasValue(0);
        }
    }

    /** 普通 RAG 回归：旧构造器的单路失败仍收敛为空并继续融合，受控入口对同一失败报告 FAILED；两条路径互不进入对方。 */
    @Test void legacyDegradationAndControlledFailureReportingStaySeparate() {
        Retriever healthy = legacy("healthy", List.of(hit("A", "healthy")));
        Retriever failing = legacy("failing", null);
        var legacyEngine = new HybridRetrievalEngine(List.of(healthy, failing), new RrfFusionStrategy(), 2, 1_000);
        assertThat(legacyEngine.retrieve("radar", TOP_K, Map.of())).extracting(RetrievalResult::getId).containsExactly("A");

        var controlled = new HybridRetrievalEngine(List.of(binding("healthy", Kind.OK), binding("failing", Kind.SOURCE_FAILURE)),
                new RrfFusionStrategy());
        var h = new ControlledEvidenceRetrievalTest.Harness();
        RagEvidenceResult result = controlled.retrieveEvidence(new RagEvidenceQuery("radar", TOP_K), h.context());
        assertThat(result.traces()).extracting(RetrievalTrace::status).containsExactly(Status.OK, Status.FAILED);
        assertThat(result.references()).extracting(RagEvidence::id).containsExactly("healthy");

        assertThatThrownBy(() -> controlled.retrieve("radar", TOP_K, Map.of())).hasMessage("LEGACY_RETRIEVAL_UNBOUND");
        assertThatThrownBy(() -> legacyEngine.retrieveEvidence(new RagEvidenceQuery("radar", TOP_K), h.context()))
                .hasMessage("CONTROLLED_RETRIEVAL_UNSUPPORTED");
    }

    static Set<Capability> declare(List<Constraint> scope, Declared declared) {
        var declaredSet = new HashSet<Capability>();
        for (Constraint constraint : scope) {
            Capability c = constraint.capability();
            declaredSet.add(switch (declared) {
                case EXACT, SUPERSET, PARTIAL -> c;
                case OTHER_OPERATOR -> new Capability(c.key(), c.operator() == Operator.EQ ? Operator.IN : Operator.EQ, c.valueType());
                case OTHER_VALUE_TYPE -> new Capability(c.key(), c.operator(), switch (c.valueType()) {
                    case STRING -> ValueType.BOOLEAN;
                    case BOOLEAN -> ValueType.NUMBER;
                    case NUMBER -> ValueType.STRING;
                });
                case OTHER_KEY -> new Capability(c.key() + "_x", c.operator(), c.valueType());
            });
        }
        if (declared == Declared.SUPERSET) declaredSet.add(new Capability("extra", Operator.EQ, ValueType.STRING));
        if (declared == Declared.PARTIAL) declaredSet.remove(scope.getLast().capability());
        return declaredSet;
    }

    static RagSourceBinding binding(String id, Kind kind) {
        RagSourceBinding.Retriever retriever = (q, k, s, c) -> {
            assertThat(q.getText()).isEqualTo("radar");
            assertThat(s).isEqualTo(SCOPE);
            assertThat(k).isEqualTo(TOP_K);
            switch (kind) {
                case SCOPE_REJECTED -> throw new AssertionError("范围被拒绝的来源不得分发");
                case UNMETERED -> { return List.of(hit(id, "source excerpt")); }
                default -> c.beforeRemote();
            }
            return switch (kind) {
                case OK -> List.of(hit(id, "source excerpt"));
                case EMPTY -> List.of();
                case SOURCE_FAILURE -> throw new IllegalStateException("secret-body-" + id);
                case TIMED_OUT -> throw new TimeoutException("secret-timeout-" + id);
                case CANCELLED -> throw new CancellationException("secret-cancel-" + id);
                case INVALID_RESULT -> List.of(hit(id + "-1", "x"), hit(id + "-2", "x"), hit(id + "-3", "x"), hit(id + "-4", "x"));
                case RESULT_LIMIT -> List.of(hit(id, "x".repeat(20_000)));
                case RESPONSE_LIMIT -> throw new IllegalStateException("RESPONSE_LIMIT");
                case RESOURCE_REJECTED -> throw new RejectedExecutionException("secret-pool-" + id);
                default -> throw new AssertionError(kind);
            };
        };
        return new RagSourceBinding(id, kind.eligible ? Set.of(PUBLIC) : Set.of(), 1, 2_000, 16_384, Set.of("version"), retriever);
    }

    static Retriever legacy(String name, List<RetrievalResult> hits) {
        return new Retriever() {
            @Override public List<RetrievalResult> retrieve(String query, int topK, Map<String, Object> filter) {
                if (hits == null) throw new IllegalStateException("secret-body-" + name);
                return hits;
            }
            @Override public String getName() { return name; }
            @Override public double getWeight() { return 1; }
        };
    }

    static RetrievalResult hit(String id, String content) {
        return RetrievalResult.builder().id(id).content(content).source("test").score(1)
                .metadata(Map.of("version", "v1")).build();
    }
}
