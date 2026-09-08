package io.nebula.ai.agent.context;

import io.nebula.ai.agent.schema.ProtocolJson;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.*;

class ContextProjectorTest {
    static long bytes(Map<String, Object> value) { return ProtocolJson.write(value).getBytes(StandardCharsets.UTF_8).length; }

    @Test void allRequiredReferencesSurviveDetailOmissionInStableOrder() {
        var refs = IntStream.rangeClosed(1, 220).mapToObj(i -> "ref-" + i).toList();
        var required = Map.<String, Object>of("references", refs, "query", "服务状态", "constraints", List.of("must-keep"));
        var details = refs.stream().map(ref -> new ContextProjector.Detail(ref, 1, Map.of("text", "明细".repeat(200)))).toList();
        var projected = ContextProjector.select(required, details, 7000, "TEST_UTF8_BYTES", ContextProjectorTest::bytes);
        assertThat(projected.value().get("required")).isEqualTo(ProtocolJson.immutableObject(required));
        assertThat(projected.omitted()).isNotEmpty().isSubsetOf(refs); assertThat(projected.measured()).isLessThanOrEqualTo(7000);
        assertThat(ContextProjector.select(required, details, 7000, "TEST_UTF8_BYTES", ContextProjectorTest::bytes)).isEqualTo(projected);
    }
    @Test void exactMinimumBoundaryAndWholePayloadAccounting() {
        var required = Map.<String, Object>of("query", "必须保留");
        var result = ContextProjector.select(required, List.of(), 1000, "TEST_UTF8_BYTES", value -> bytes(value) + 500);
        assertThat(result.measured()).isEqualTo(bytes(result.value()) + 500);
        assertThat(ContextProjector.select(required, List.of(), result.measured(), "TEST_UTF8_BYTES", value -> bytes(value) + 500)).isEqualTo(result);
        assertThatThrownBy(() -> ContextProjector.select(required, List.of(), result.measured() - 1, "TEST_UTF8_BYTES", value -> bytes(value) + 500))
                .hasMessage("CONTEXT_LIMIT");
    }
    @Test void immutableInputsAndResultsCannotBeChangedByMeterOrCaller() {
        var detail = new ContextProjector.Detail("one", 1, Map.of("nested", List.of("a")));
        var result = ContextProjector.select(Map.of("query", "q"), List.of(detail), 1000, "TEST", value -> {
            assertThatThrownBy(value::clear).isInstanceOf(UnsupportedOperationException.class); return bytes(value);
        });
        assertThatThrownBy(() -> result.value().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> detail.value().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
    @ParameterizedTest @ValueSource(longs = {-1, Long.MIN_VALUE})
    void negativeMeasurementsAreNotFreeInput(long value) {
        assertThatThrownBy(() -> ContextProjector.select(Map.of(), List.of(), 100, "TEST", ignored -> value))
                .hasMessage("INVALID_CONTEXT_MEASUREMENT");
    }
    @Test void duplicateDetailIdsRejectRatherThanOverwritingOneFact() {
        var detail = new ContextProjector.Detail("same", 1, Map.of());
        assertThatThrownBy(() -> ContextProjector.select(Map.of(), List.of(detail, detail), 1000, "TEST", ContextProjectorTest::bytes))
                .hasMessage("INVALID_CONTEXT_DETAILS");
    }
    @Test void zeroBudgetDoesNotCallMeter() {
        assertThatThrownBy(() -> ContextProjector.select(Map.of(), List.of(), 0, "TEST", ignored -> { throw new AssertionError(); }))
                .hasMessage("INVALID_CONTEXT_BUDGET");
    }
}
