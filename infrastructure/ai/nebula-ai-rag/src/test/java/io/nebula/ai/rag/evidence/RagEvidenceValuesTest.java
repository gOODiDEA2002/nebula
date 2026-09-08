package io.nebula.ai.rag.evidence;

import io.nebula.ai.rag.fusion.RrfFusionStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static io.nebula.ai.rag.evidence.ControlledEvidenceRetrievalTest.*;
import static io.nebula.ai.rag.evidence.RagScope.*;
import static io.nebula.ai.rag.evidence.RetrievalTrace.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RagEvidenceValuesTest {
    @ParameterizedTest
    @ValueSource(strings = {"blank-query", "zero-k", "many-k", "empty-scope", "too-small-result", "duplicate-binding", "too-many-bindings"})
    void invalidRequestAndCatalogCannotStartAnySource(String kind) {
        var h = new Harness();
        var source = binding("same", Set.of(PUBLIC), (q, k, s, c) -> { throw new AssertionError(); });
        assertThatThrownBy(() -> {
            switch (kind) {
                case "blank-query" -> new RagEvidenceQuery(" ", 1);
                case "zero-k" -> new RagEvidenceQuery("q", 0);
                case "many-k" -> new RagEvidenceQuery("q", 101);
                case "empty-scope" -> { h.scope = List.of(); h.context(); }
                case "too-small-result" -> new RagResultLimits(128, 16_383);
                case "duplicate-binding" -> new ControlledEvidenceRetrieval(List.of(source, source), new RrfFusionStrategy());
                default -> new ControlledEvidenceRetrieval(java.util.Collections.nCopies(17, source), new RrfFusionStrategy());
            }
        }).isInstanceOf(IllegalArgumentException.class);
        assertThat(h.remote).hasValue(0); assertThat(h.submissions).hasValue(0);
    }

    @Test void traceDoesNotAllowForgedEmptySuccessOrUndispatchedCost() {
        assertThatThrownBy(() -> new RetrievalTrace("source", "v0", EMPTY, RetrievalTrace.ScopeCheck.ACCEPTED,
                false, 0, 0, 0, 0, null)).hasMessage("INVALID_RETRIEVAL_TRACE");
        assertThatThrownBy(() -> new RetrievalTrace("source", "v0", SCOPE_REJECTED, RetrievalTrace.ScopeCheck.REJECTED,
                true, 1, -1, 0, 0, "SCOPE_UNSUPPORTED")).hasMessage("INVALID_RETRIEVAL_TRACE");
        assertThatThrownBy(() -> new RetrievalTrace("source", "v0", FAILED, RetrievalTrace.ScopeCheck.ACCEPTED,
                true, 1, 1, 1, 0, "SOURCE_FAILURE")).hasMessage("INVALID_RETRIEVAL_TRACE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"STRING", "BOOLEAN", "NUMBER"})
    void typedInIsDeliveredWithoutCoercion(String type) {
        ValueType valueType = ValueType.valueOf(type);
        List<Object> values = switch (valueType) {
            case STRING -> List.of("a", "b");
            case BOOLEAN -> List.of(true, false);
            case NUMBER -> List.of(new BigDecimal("9007199254740993.1234567890123456789"), new BigDecimal("0.2"));
        };
        var capability = new Capability("scope", Operator.IN, valueType);
        var h = new Harness(); h.scope = List.of(new Constraint(capability, values));
        var result = h.query(List.of(binding("source", Set.of(capability), (q, k, s, c) -> {
            assertThat(s.getFirst().values()).isEqualTo(values);
            c.beforeRemote(); return List.of(hit("id", "vector"));
        })));
        assertThat(result.traces().getFirst().status()).isEqualTo(OK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"key-case", "operator", "type"})
    void sameLookingCapabilityDoesNotAuthorizeStrongerScope(String difference) {
        Capability other = switch (difference) {
            case "key-case" -> new Capability("VISIBILITY", Operator.EQ, ValueType.STRING);
            case "operator" -> new Capability("visibility", Operator.IN, ValueType.STRING);
            default -> new Capability("visibility", Operator.EQ, ValueType.BOOLEAN);
        };
        var h = new Harness();
        var result = h.query(List.of(binding("source", Set.of(other), (q, k, s, c) -> { throw new AssertionError(); })));
        assertThat(result.traces().getFirst().status()).isEqualTo(SCOPE_REJECTED);
        assertThat(h.submissions).hasValue(0);
    }

    @Test void scopeAndBindingAreFrozenBeforeSourceExecution() {
        var capabilities = new HashSet<>(Set.of(PUBLIC));
        var values = new ArrayList<Object>(List.of("PUBLIC"));
        var constraints = new ArrayList<>(List.of(new Constraint(PUBLIC, values)));
        var h = new Harness(); h.scope = constraints;
        var context = h.context();
        var binding = binding("source", capabilities, (q, k, s, c) -> {
            assertThat(s).isEqualTo(SCOPE); c.beforeRemote(); return List.of(hit("id", "vector"));
        });
        capabilities.clear(); values.clear(); constraints.clear();
        var result = new ControlledEvidenceRetrieval(List.of(binding), new RrfFusionStrategy())
                .retrieve(new RagEvidenceQuery("radar", 1), context);
        assertThat(result.references()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "null", "many-eq", "wrong-type", "long-value", "huge-number"})
    void malformedScopeIsRejectedBeforeAnyDispatch(String kind) {
        var capability = kind.equals("huge-number") ? new Capability("n", Operator.EQ, ValueType.NUMBER) : PUBLIC;
        List<Object> values = switch (kind) {
            case "empty" -> List.of();
            case "null" -> Arrays.asList((Object) null);
            case "many-eq" -> List.of("a", "b");
            case "wrong-type" -> List.of(true);
            case "long-value" -> List.of("x".repeat(257));
            default -> List.of(new BigDecimal("1E+1000000"));
        };
        assertThatThrownBy(() -> new Constraint(capability, values)).isInstanceOf(RuntimeException.class);
    }

    @Test void rawObjectsCannotMutateStoredRoutesOrFusedReferences() {
        var h = new Harness();
        var decimal = new BigDecimal("9007199254740993.123456789012345678901");
        var nested = new LinkedHashMap<String, Object>(); nested.put("value", decimal); nested.put("unknown", null);
        var list = new ArrayList<Object>(List.of(nested));
        var raw = hit("id", "vector");
        var metadata = new HashMap<String, Object>(); metadata.put("details", list); metadata.put("secret", new Object());
        raw.setMetadata(metadata);
        var result = h.query(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> { c.beforeRemote(); return List.of(raw); })));
        String before = result.toString();
        raw.setContent("changed"); nested.put("value", 0); list.clear(); metadata.clear();
        assertThat(result.toString()).isEqualTo(before).contains(decimal.toPlainString()).contains("unknown=null").doesNotContain("secret");
        var frozen = result.routes().getFirst().records().getFirst();
        assertThatThrownBy(() -> frozen.metadata().put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((List<?>) frozen.metadata().get("details")).clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> result.references().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void sameIdWithConflictingContentVersionsKeepsBothObservations() {
        var h = new Harness();
        var result = h.query(List.of(binding("vector", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); return List.of(hit("same", "vector"));
        }), binding("keyword", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); var row = hit("same", "keyword"); row.setContent("other version");
            row.setMetadata(Map.of("version", "v2")); return List.of(row);
        })));
        assertThat(result.references()).hasSize(1);
        assertThat(result.routes().stream().flatMap(r -> r.records().stream())).extracting(RagEvidence::content)
                .containsExactly("source excerpt", "other version");
        assertThat(result.routes().getLast().records().getFirst().metadata()).containsEntry("version", "v2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"cycle", "object", "nan", "bad-unicode", "deep", "huge-number"})
    void unsafeAcceptedMetadataCannotBecomeEvidence(String kind) {
        var h = new Harness(); var metadata = new HashMap<String, Object>();
        Object value = switch (kind) {
            case "cycle" -> metadata;
            case "object" -> new Object();
            case "nan" -> Double.NaN;
            case "bad-unicode" -> "\uD800";
            case "huge-number" -> new BigDecimal("1E+1000000");
            default -> { Object nested = "x"; for (int i = 0; i < 35; i++) nested = List.of(nested); yield nested; }
        };
        metadata.put("details", value);
        var result = h.query(List.of(binding("source", Set.of(PUBLIC), (q, k, s, c) -> {
            c.beforeRemote(); var row = hit("id", "vector"); row.setMetadata(metadata); return List.of(row);
        })));
        assertThat(result.traces().getFirst().status()).isEqualTo(FAILED);
        assertThat(result.routes().getFirst().records()).isEmpty();
        assertThat(result.references()).isEmpty();
    }

    @Test void perSourceByteBoundaryAcceptsExactAndRejectsOneByteLess() {
        var raw = hit("id", "vector");
        raw.setContent("中\n\"".repeat(50));
        var expected = new RagEvidence(raw.getId(), raw.getContent(), raw.getMetadata(), raw.getScore(), raw.getSource());
        int bytes = EvidenceValues.bytes(List.of(expected));
        var source = binding("source", Set.of(PUBLIC), (q, k, s, c) -> { c.beforeRemote(); return List.of(raw); });
        var exact = new Harness(); exact.limits = new RagResultLimits(bytes, 65_536);
        assertThat(exact.query(List.of(source)).traces().getFirst().status()).isEqualTo(OK);
        var small = new Harness(); small.limits = new RagResultLimits(bytes - 1, 65_536);
        var rejected = small.query(List.of(source));
        assertThat(rejected.traces().getFirst().status()).isEqualTo(FAILED);
        assertThat(rejected.traces().getFirst().errorCode()).isEqualTo("RESULT_LIMIT");
        assertThat(rejected.traces().getFirst().returnedCount()).isEqualTo(1);
        assertThat(rejected.traces().getFirst().retainedCount()).isZero();
    }

    @Test void wholeResultStaysBoundedAndKeepsEverySourceStatus() {
        var h = new Harness(); h.limits = new RagResultLimits(4_096, 16_384);
        var sources = new ArrayList<RagSourceBinding>();
        for (int i = 0; i < 16; i++) {
            String id = "source-" + i;
            sources.add(binding(id, Set.of(PUBLIC), (q, k, s, c) -> {
                c.beforeRemote(); var row = hit(id, "vector"); row.setContent("x".repeat(3_000)); return List.of(row);
            }));
        }
        var result = h.query(sources);
        assertThat(result.routes()).hasSize(16);
        assertThat(EvidenceValues.bytes(result)).isLessThanOrEqualTo(16_384);
        assertThat(result.traces()).anyMatch(t -> "RESULT_LIMIT".equals(t.errorCode()));
    }

    @ParameterizedTest
    @ValueSource(ints = {31, 32, 33})
    void responseReadStopsAtNetworkBoundaryAndClosesStream(int size) {
        var h = new Harness(); var read = new AtomicInteger(); var closed = new AtomicInteger();
        var response = new ByteArrayInputStream(new byte[size]) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                int count = super.read(b, off, len); if (count > 0) read.addAndGet(count); return count;
            }
            @Override public void close() { closed.incrementAndGet(); }
        };
        var source = new RagSourceBinding("source", Set.of(PUBLIC), 1, 1_000, 32, Set.of(), (q, k, s, c) -> {
            c.beforeRemote(); byte[] body = c.readResponse(response); assertThat(body).hasSize(size); return List.of();
        });
        var result = h.query(List.of(source));
        assertThat(result.traces().getFirst().status()).isEqualTo(size <= 32 ? EMPTY : FAILED);
        if (size > 32) assertThat(result.traces().getFirst().errorCode()).isEqualTo("RESPONSE_LIMIT");
        assertThat(read.get()).isLessThanOrEqualTo(33); assertThat(closed).hasValue(1);
        assertThat(h.cancellation.callbacks).isEmpty();
    }
}
