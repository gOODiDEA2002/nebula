package io.nebula.ai.agent.schema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class ProtocolJsonTest {
    @Test
    void exactNumbersAndMeaningfulNullSurviveRoundTrip() {
        var input = new LinkedHashMap<String, Object>();
        input.put("decimal", new BigDecimal("12345678901234567890.12345678901234567890"));
        input.put("integer", new BigInteger("123456789012345678901234567890"));
        input.put("unknown", null);
        var read = ProtocolJson.readObject(ProtocolJson.write(input));
        assertThat((BigDecimal) read.get("decimal")).isEqualByComparingTo((BigDecimal) input.get("decimal"));
        assertThat((BigDecimal) read.get("integer")).isEqualByComparingTo(new BigDecimal((BigInteger) input.get("integer")));
        assertThat(read).containsKey("unknown").containsEntry("unknown", null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void nestedCollectionsAreCopiedAndCannotBeMutatedAfterRegistration() {
        var child = new LinkedHashMap<String, Object>(Map.of("state", "initial"));
        var list = new ArrayList<>(List.of(child));
        var input = new LinkedHashMap<String, Object>(Map.of("entries", list));
        var frozen = ProtocolJson.immutableObject(input);
        child.put("state", "changed"); list.clear(); input.clear();
        var entries = (List<Map<String, Object>>) frozen.get("entries");
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst()).containsEntry("state", "initial");
        assertThatThrownBy(entries::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> entries.getFirst().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fingerprintNormalizesObjectOrderAndDecimalScaleButKeepsArrayOrder() {
        var first = new LinkedHashMap<String, Object>();
        first.put("b", List.of(1, 2)); first.put("a", new BigDecimal("1.000"));
        var second = new LinkedHashMap<String, Object>();
        second.put("a", 1); second.put("b", List.of(1, 2));
        assertThat(ProtocolJson.fingerprint(first)).isEqualTo(ProtocolJson.fingerprint(second));
        assertThat(ProtocolJson.fingerprint(first)).isNotEqualTo(ProtocolJson.fingerprint(Map.of("a", 1, "b", List.of(2, 1))));
        assertThat(ProtocolJson.fingerprint(Map.of("n", new BigDecimal("1.00000000000000001"))))
                .isNotEqualTo(ProtocolJson.fingerprint(Map.of("n", new BigDecimal("1.00000000000000002"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "42", "{\"a\":1,\"a\":2}", "{} {}", "{} trailing"})
    void rejectsAmbiguousOrNonObjectJson(String raw) {
        assertThatThrownBy(() -> ProtocolJson.readObject(raw)).isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{", "{\"private\":", "{\"a\":1,\"a\":2}", "{} trailing"})
    void malformedJsonUsesASanitizedPublicArgumentError(String raw) {
        assertThatThrownBy(() -> ProtocolJson.readObject(raw)).isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("RUN_PROTOCOL_INVALID_JSON").hasNoCause();
    }

    @Test
    void rejectsNonJsonNumbersAndObjectsInsteadOfSerializingArbitraryGetters() {
        for (Object value : List.of(Double.NaN, Double.POSITIVE_INFINITY, new AtomicInteger(1), new Object(), new int[]{1})) {
            assertThatThrownBy(() -> ProtocolJson.write(Map.of("value", value))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ProtocolJson.write(Map.of("n", new BigInteger("1".repeat(65)))))
                .hasMessage("RUN_PROTOCOL_JSON_NUMBER");
    }

    @Test
    void enforcesUtf8BytesKeysDepthAndNodeCountsBeforeAcceptingValues() {
        assertThatThrownBy(() -> ProtocolJson.write(Map.of("v", "中".repeat(350_000))))
                .hasMessage("RUN_PROTOCOL_BYTE_LIMIT");
        assertThatThrownBy(() -> ProtocolJson.write(Map.of("k".repeat(257), "v")))
                .hasMessage("RUN_PROTOCOL_JSON_KEY");
        Object nested = "v";
        for (int i = 0; i < 33; i++) nested = List.of(nested);
        Object tooDeep = nested;
        assertThatThrownBy(() -> ProtocolJson.write(Map.of("v", tooDeep)))
                .hasMessage("RUN_PROTOCOL_JSON_RESOURCE_LIMIT");
        var overPayloadNodes = Map.<String, Object>of("v", java.util.Collections.nCopies(65_536, true));
        assertThatThrownBy(() -> ProtocolJson.write(overPayloadNodes))
                .hasMessage("RUN_PROTOCOL_JSON_RESOURCE_LIMIT");
        assertThatThrownBy(() -> ProtocolJson.fingerprint(overPayloadNodes, ProtocolJson.MAX_ENVELOPE_BYTES))
                .hasMessage("RUN_PROTOCOL_JSON_RESOURCE_LIMIT");
        assertThat(ProtocolJson.fingerprintSnapshot(overPayloadNodes)).hasSize(64);
        assertThat(ProtocolJson.fingerprintSnapshot(Map.of("v", java.util.Collections.nCopies(131_069, true))))
                .hasSize(64);
        assertThatThrownBy(() -> ProtocolJson.fingerprintSnapshot(Map.of("v", java.util.Collections.nCopies(131_070, true))))
                .hasMessage("RUN_PROTOCOL_JSON_RESOURCE_LIMIT");
    }
}
