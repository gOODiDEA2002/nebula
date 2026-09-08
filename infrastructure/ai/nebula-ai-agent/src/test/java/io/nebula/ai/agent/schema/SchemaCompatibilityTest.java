package io.nebula.ai.agent.schema;

import io.nebula.ai.agent.schema.SchemaRegistry.CompiledSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 公共登记入口的格式、资源与引用边界回归。 */
class SchemaCompatibilityTest {
    private static final String CONTRACT = """
            {
              "$schema":"https://json-schema.org/draft/2020-12/schema",
              "$defs": {
                "subject": {"type":"object", "required":["kind","id"], "additionalProperties":false,
                  "properties":{"kind":{"enum":["SERVICE","RESOURCE","CATEGORY"]},
                                "id":{"type":"string","minLength":1,"maxLength":64}}}
              },
              "type":"object", "required":["version","subject","value","refs","observedAt"],
              "additionalProperties":false,
              "properties": {
                "version":{"const":"1.0"},
                "subject":{"$ref":"#/$defs/subject"},
                "value":{"oneOf":[{"type":"boolean"},{"type":"number","minimum":0},
                                    {"type":"string","minLength":1,"maxLength":4}]},
                "refs":{"type":"array","items":{"type":"string","minLength":1},
                        "minItems":1,"maxItems":2,"uniqueItems":true},
                "observedAt":{"type":"string","format":"date-time"}
              }
            }
            """;
    private static final String VALID = """
            {"version":"1.0","subject":{"kind":"SERVICE","id":"entity-1"},
             "value":true,"refs":["source-1"],"observedAt":"2026-09-05T00:00:00Z"}
            """;

    @Test
    void jackson3Draft202012LocalReferencesAndValueTypesWork() {
        CompiledSchema schema = compile(CONTRACT);
        for (String value : new String[]{"true", "12.5", "\"服务资源\""}) {
            assertThat(schema.validate(parse(VALID.replace("true", value)))).isEmpty();
        }
        assertThat(schema.validate(parse(VALID.replace("true", "-1")))).isNotEmpty();
        assertThat(schema.validate(parse(VALID.replace("true", "null")))).isNotEmpty();
        assertThat(schema.validate(parse(VALID.replace("true", "{}")))).isNotEmpty();
    }

    @Test
    void rejectsUnknownFieldMissingRequiredWrongEnumAndVersion() {
        CompiledSchema schema = compile(CONTRACT);
        for (String invalid : new String[]{VALID.replace("\"value\":true,", ""),
                VALID.replace("\"value\":true", "\"value\":true,\"text\":\"invented\""),
                VALID.replace("SERVICE", "TITLE"), VALID.replace("1.0", "2.0")}) {
            assertThat(schema.validate(parse(invalid))).isNotEmpty();
        }
    }

    @Test
    void enforcesArrayUniquenessSizeFormatAndUnicodeLength() {
        CompiledSchema schema = compile(CONTRACT);
        assertThat(schema.validate(parse(VALID.replace("source-1", "源")))).isEmpty();
        for (String invalid : new String[]{VALID.replace("[\"source-1\"]", "[]"),
                VALID.replace("[\"source-1\"]", "[\"a\",\"a\"]"),
                VALID.replace("[\"source-1\"]", "[\"a\",\"b\",\"c\"]"),
                VALID.replace("2026-09-05T00:00:00Z", "not-a-date"),
                VALID.replace("true", "\"这是五个字\"")}) {
            assertThat(schema.validate(parse(invalid))).isNotEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.invalid/schema", "http://127.0.0.1/schema", "file:///schema", "other.json"})
    void rejectsNonLocalReferencesBeforeLibraryResolution(String ref) {
        assertThatThrownBy(() -> compile("{\"$ref\":\"" + ref + "\"}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("EXTERNAL_SCHEMA_REF");
    }

    @Test
    void rejectsUnsupportedKeywordsAndDialectsInsteadOfIgnoringThem() {
        assertThatThrownBy(() -> compile("{\"unsupportedLimit\":1}"))
                .hasMessage("UNSUPPORTED_SCHEMA_KEYWORD:unsupportedLimit");
        assertThatThrownBy(() -> compile("{\"$schema\":\"http://json-schema.org/draft-07/schema#\"}"))
                .hasMessage("UNSUPPORTED_DIALECT");
        // 仅接受有界 ASCII 子集；分组与无界重复仍拒绝。
        assertThatThrownBy(() -> compile("{\"type\":\"string\",\"pattern\":\"(a+)+$\"}"))
                .hasMessage("UNSUPPORTED_SCHEMA_PATTERN");
    }

    @Test
    void rejectsDuplicateFieldsOversizeAndDeepJsonBeforeSchema() {
        assertThatThrownBy(() -> parse("{\"a\":1,\"a\":2}")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> parse("[".repeat(40) + "0" + "]".repeat(40))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> parse(" ".repeat(SchemaRegistry.MAX_DOCUMENT_BYTES + 1))).hasMessage("JSON_BYTE_LIMIT");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"$defs\":{\"a\":{\"$ref\":\"#/$defs/a\"}}}",
            "{\"$defs\":{\"a\":{\"$ref\":\"#/$defs/b\"},\"b\":{\"$ref\":\"#/$defs/a\"}}}",
            "{\"$defs\":{\"a\":{\"properties\":{\"child\":{\"$ref\":\"#/$defs/a\"}}}}}"
    })
    void rejectsCyclesBeforeLibraryCompilationIncludingUnusedDefinitions(String raw) {
        assertThatThrownBy(() -> compile(raw)).hasMessage("SCHEMA_REF_CYCLE");
    }

    @Test
    void rejectsMissingReferencesAndReferencesIntoDataInsteadOfSchemaNodes() {
        assertThatThrownBy(() -> compile("{\"$ref\":\"#/$defs/missing\"}"))
                .hasMessage("SCHEMA_REF_TARGET");
        assertThatThrownBy(() -> compile("""
                {"$defs":{"a":{"const":{"untrusted":true}}},"$ref":"#/$defs/a/const/untrusted"}
                """)).hasMessage("SCHEMA_REF_TARGET");
    }

    @Test
    void resolvesEscapedPointersAndAllowsBoundedSharedDefinitions() {
        CompiledSchema schema = compile("""
                {"$defs":{"a/b~c":{"type":"string"}},"allOf":[
                  {"$ref":"#/$defs/a~1b~0c"},{"$ref":"#/$defs/a~1b~0c"}]}
                """);
        assertThat(schema.validate(parse("\"value\""))).isEmpty();
        assertThat(schema.validate(parse("42"))).isNotEmpty();
    }

    @Test
    void rejectsAcyclicReferenceExpansionBeforeLibraryCompilation() {
        List<String> definitions = new ArrayList<>();
        definitions.add("\"n0\":{\"type\":\"string\"}");
        for (int i = 1; i <= 12; i++) {
            String reference = "{\"$ref\":\"#/$defs/n" + (i - 1) + "\"}";
            definitions.add("\"n" + i + "\":{\"allOf\":[" + reference + "," + reference + "]}");
        }
        String raw = "{\"$defs\":{" + String.join(",", definitions) + "},\"$ref\":\"#/$defs/n12\"}";
        assertThatThrownBy(() -> compile(raw)).hasMessage("SCHEMA_EXPANSION_LIMIT");
    }

    @Test
    void rejectsMalformedSchemaContainersBeforeLibraryCompilation() {
        for (String raw : List.of("{\"properties\":[]}", "{\"$defs\":null}",
                "{\"allOf\":{}}", "{\"$ref\":1}")) {
            assertThatThrownBy(() -> compile(raw)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    static String parse(String raw) { SchemaRegistry.compile("true").validate(raw); return raw; }

    static CompiledSchema compile(String raw) { return SchemaRegistry.compile(raw); }
}
