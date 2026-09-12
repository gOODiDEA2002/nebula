package io.nebula.ai.agent.schema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class SchemaRegistryTest {
    private static final JsonMapper JSON = JsonMapper.shared();

    @Test void missingRequiredPropertyReportsItsEscapedFieldPathWithoutInputValues() {
        var schema = SchemaRegistry.compile("""
                {"type":"object","properties":{"profile":{"type":"object","required":["company/id"],
                "properties":{"company/id":{"type":"string"},"token":{"type":"string"}}}}}
                """);
        var violations = schema.validate("{\"profile\":{\"token\":\"private credential\"}}");
        assertThat(violations).containsExactly(new SchemaRegistry.Violation("required", "/profile/company~1id"));
        assertThat(violations.toString()).doesNotContain("private credential", "token");
    }

    @Test
    void boundedAsciiPatternsKeepAnchorsLengthAndCharacterSemantics() {
        var schema = SchemaRegistry.compile(JSON.writeValueAsString(Map.of("type", "string", "maxLength", 64,
                "pattern", "^[a-z][a-z0-9_-]{0,63}$")));
        for (String valid : List.of("a", "c1", "a_b-9", "a".repeat(64))) {
            assertThat(schema.validate(JSON.writeValueAsString(valid))).as(valid).isEmpty();
        }
        for (String invalid : List.of("", "A", "1a", "a.b", "a b", "汉", "a\n", "a\r\n", "a\u2028", "a".repeat(65), "a".repeat(16384))) {
            assertThat(schema.validate(JSON.writeValueAsString(invalid))).as("length=" + invalid.length()).isNotEmpty();
        }
        var code = SchemaRegistry.compile(JSON.writeValueAsString(Map.of("type", "string", "maxLength", 5,
                "pattern", "^[A-Z][0-9]{2,4}$")));
        assertThat(code.validate(JSON.writeValueAsString("A12"))).isEmpty();
        assertThat(code.validate(JSON.writeValueAsString("A1"))).isNotEmpty();
        assertThat(code.validate(JSON.writeValueAsString("A12345"))).isNotEmpty();
        var single = SchemaRegistry.compile("{\"type\":\"string\",\"maxLength\":1,\"pattern\":\"^[a-z]$\"}");
        assertThat(single.validate(JSON.writeValueAsString("x"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"(a+)+$", "^[a-z]+$", "^[a-z]*$", "^[a-z]?$", "^[a-z][a-z]{0,}$",
            "^[a-z][a-z]{0,256}$", "^[a-z][a-z]{9,2}$", "^[a-z][a-z]{0,999999999}$", "^[a-z][a-z]{00,63}$",
            "^[^a-z]$", "^[A-z]$", "^[z-a]$", "^[a-z&&b]$", "^\\w$", "^(a|b)$", "^([a-z])\\1$",
            "^[a-z]", "[a-z]$", "^[]$", "^[a-z][a-z][a-z]$", "^a$", "^[a-z][a-z]{0,63}?$"})
    void unsupportedRegexGrammarNeverReachesLibraryCompilation(String pattern) {
        assertThatThrownBy(() -> SchemaRegistry.compile(JSON.writeValueAsString(Map.of("type", "string", "maxLength", 64,
                "pattern", pattern)))).hasMessage("UNSUPPORTED_SCHEMA_PATTERN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"type\":\"string\"}", "{\"type\":\"integer\",\"maxLength\":64}",
            "{\"type\":\"string\",\"maxLength\":0}", "{\"type\":\"string\",\"maxLength\":65}",
            "{\"type\":\"string\",\"maxLength\":1.5}"})
    void patternRequiresExplicitCompatibleStringLength(String raw) {
        var node = JSON.readTree(raw).deepCopy();
        ((tools.jackson.databind.node.ObjectNode) node).put("pattern", "^[a-z][a-z0-9_-]{0,63}$");
        assertThatThrownBy(() -> SchemaRegistry.compile(node.toString())).hasMessage("PATTERN_LENGTH_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"type\":42}", "{\"type\":\"made-up\"}", "{\"type\":[\"string\",\"string\"]}",
            "{\"maxItems\":-1}", "{\"minLength\":1.2}", "{\"multipleOf\":0}",
            "{\"required\":[\"x\",\"x\"]}", "{\"enum\":42}", "{\"uniqueItems\":\"true\"}"})
    void bundledMetaSchemaRejectsInvalidKeywordValues(String raw) {
        assertThatThrownBy(() -> SchemaRegistry.compile(raw)).hasMessage("SCHEMA_META_INVALID");
    }

    @Test
    void unsupportedFormatAndOversizedPatternAreRejected() {
        assertThatThrownBy(() -> SchemaRegistry.compile("{\"format\":\"unknown-format\"}"))
                .hasMessage("UNSUPPORTED_SCHEMA_FORMAT");
        assertThatThrownBy(() -> SchemaRegistry.compile(JSON.writeValueAsString(Map.of("type", "string", "maxLength", 1,
                "pattern", "^[" + "a".repeat(130) + "]$")))).hasMessage("UNSUPPORTED_SCHEMA_PATTERN");
    }

    @Test
    void measuredNodeLimitHasAnExactAcceptedAndRejectedBoundary() {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (int i = 0; i < 511; i++) properties.put("p" + i, true);
        String raw = JSON.writeValueAsString(Map.of("properties", properties));
        var registered = SchemaRegistry.compile(raw);
        assertThat(registered.metrics().nodes()).isEqualTo(512);
        assertThat(registered.metrics().expandedNodes()).isEqualTo(512);
        assertThat(registered.validate("{}")).isEmpty();
        properties.put("tooMany", true);
        assertThatThrownBy(() -> SchemaRegistry.compile(JSON.writeValueAsString(Map.of("properties", properties))))
                .hasMessage("SCHEMA_NODE_LIMIT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"#/$defs/a%2Fb", "#/$defs/a~2", "#/$defs/a~"})
    void nonCanonicalPointerEncodingCannotDisagreeWithThePreflightGraph(String reference) {
        assertThatThrownBy(() -> SchemaRegistry.compile(JSON.writeValueAsString(Map.of("$ref", reference))))
                .hasMessage("UNSUPPORTED_SCHEMA_REF_ENCODING");
    }
}
