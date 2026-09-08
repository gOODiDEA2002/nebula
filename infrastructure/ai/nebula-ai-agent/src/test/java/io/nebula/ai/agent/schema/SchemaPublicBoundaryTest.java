package io.nebula.ai.agent.schema;

import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class SchemaPublicBoundaryTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "{} {}", "true false", "{\"type\":\"string\",\"type\":\"number\"}"})
    void schemaRegistrationRejectsDuplicateOrTrailingInput(String raw) {
        assertThatThrownBy(() -> SchemaRegistry.compile(raw)).isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{} {}", "{\"a\":1,\"a\":2}", "null true"})
    void validSchemaDoesNotMakeMalformedInputValid(String raw) {
        var schema = SchemaRegistry.compile("true");
        assertThatThrownBy(() -> schema.validate(raw)).hasMessage("JSON_INVALID");
    }

    @Test
    void validationStopsAtFirstErrorAndDoesNotIncludeInputValues() {
        var schema = SchemaRegistry.compile("{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}");
        var violations = schema.validate("[\"private-value\",\"another-private-value\"]");
        assertThat(violations).hasSize(1);
        assertThat(violations.getFirst().keyword()).isEqualTo("type");
        assertThat(violations.toString()).doesNotContain("private-value");
        assertThatThrownBy(() -> violations.clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void exactDecimalComparisonDoesNotRoundThroughDouble() {
        var schema = SchemaRegistry.compile("{\"const\":1.00000000000000001}");
        assertThat(schema.validate("1.00000000000000001")).isEmpty();
        assertThat(schema.validate("1.00000000000000002")).isNotEmpty();
    }

    @Test
    void catalogUsesItsRegisteredInputAndOutputSchemasWithoutBypassCallback() {
        var identity = new ToolCatalogSnapshot.Identity("run", "app", "service", "owner", "scope", Set.of(),
                Set.of(ToolCatalogSnapshot.DataClass.PUBLIC));
        var schema = Map.<String, Object>of("type", "object", "required", List.of("q"),
                "additionalProperties", false, "properties", Map.of("q", Map.of("type", "string")));
        var descriptor = new ToolCatalogSnapshot.Descriptor("lookup", "binding", "wire", "v1", true, Set.of(),
                ToolCatalogSnapshot.DataClass.PUBLIC, "p1", schema, schema, Map.of());
        var catalog = new ToolCatalogSnapshot(identity, "v1", List.of(descriptor));
        catalog.validateInput("lookup", Map.of("q", "ok"));
        catalog.validateOutput("lookup", Map.of("q", "ok"));
        assertThatThrownBy(() -> catalog.validateInput("lookup", Map.of())).hasMessage("SCHEMA_VALIDATION_FAILED");
        assertThatThrownBy(() -> catalog.validateOutput("lookup", Map.of("q", 1))).hasMessage("SCHEMA_VALIDATION_FAILED");
        assertThatThrownBy(() -> catalog.validateInput("unknown", Map.of())).hasMessage("UNKNOWN_TOOL");
    }

    @Test
    void publicSignaturesDoNotExposeSerializationOrValidationLibraries() {
        for (Class<?> type : List.of(SchemaRegistry.class, SchemaRegistry.CompiledSchema.class,
                SchemaRegistry.Metrics.class, SchemaRegistry.Violation.class, ProtocolJson.class, ToolCatalogSnapshot.class)) {
            for (var method : type.getDeclaredMethods()) {
                if (Modifier.isPublic(method.getModifiers())) {
                    assertThat(method.toGenericString()).doesNotContain("tools.jackson", "com.networknt", "org.springframework");
                }
            }
            for (var constructor : type.getConstructors()) {
                assertThat(constructor.toGenericString()).doesNotContain("tools.jackson", "com.networknt", "org.springframework");
            }
        }
    }
}
