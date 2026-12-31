package io.nebula.ai.agent.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.tool.ToolCatalogSnapshot.*;
import static org.assertj.core.api.Assertions.*;

class ToolCatalogSnapshotTest {
    static final Map<String, Object> SCHEMA = Map.of("type", "object", "additionalProperties", false);
    static Identity identity() { return new Identity("run", "app", "service", "owner", "scope-v1", Set.of("read"), Set.of(DataClass.PUBLIC, DataClass.DELEGATED)); }
    static Descriptor descriptor(String tool, String binding, String wire, String revision, DataClass dataClass) {
        return new Descriptor(tool, binding, wire, revision, true, Set.of("read"), dataClass, "projection-v1", SCHEMA, SCHEMA, Map.of("attempts", 1));
    }
    static ToolCatalogSnapshot catalog(Identity identity, List<Descriptor> descriptors) {
        return new ToolCatalogSnapshot(identity, "catalog-v1", descriptors);
    }

    @Test
    @SuppressWarnings("unchecked")
    void nestedSchemaAndBindingMetadataAreDeepFrozenBeforeDiscoveryCanChange() {
        var property = new LinkedHashMap<String, Object>(Map.of("type", "string", "maxLength", 10));
        var schema = new LinkedHashMap<String, Object>(Map.of("type", "object", "properties", Map.of("q", property)));
        var metadata = new LinkedHashMap<String, Object>(Map.of("nested", new ArrayList<>(List.of("v1"))));
        var descriptor = new Descriptor("lookup", "local.v1", "wire_lookup", "catalog-v1", true, Set.of("read"), DataClass.PUBLIC,
                "projection-v1", schema, SCHEMA, metadata);
        var entries = new ArrayList<>(List.of(descriptor)); var catalog = catalog(identity(), entries);
        property.put("maxLength", 1000); ((List<String>) metadata.get("nested")).add("v2"); entries.clear();
        assertThat(catalog.descriptor("lookup").inputSchema().toString()).contains("maxLength=10").doesNotContain("1000");
        assertThat(catalog.descriptor("lookup").bindingMetadata().toString()).doesNotContain("v2");
        assertThatThrownBy(() -> ((Map<String, Object>) catalog.descriptor("lookup").inputSchema().get("properties")).clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"run", "application", "service", "owner", "scope", "permission", "phase", "call", "revision", "wire", "data"})
    void everyAuthorityLayerCanDenyBeforeAnySourceCall(String denial) {
        var base = identity(); var tool = descriptor("lookup", "local.v1", "wire_lookup", "catalog-v1", DataClass.DELEGATED);
        var catalog = catalog(base, List.of(tool));
        var current = new Identity(denial.equals("run") ? "other" : base.runId(), denial.equals("application") ? "other" : base.applicationId(),
                denial.equals("service") ? "other" : base.servicePrincipal(), denial.equals("owner") ? "other" : base.userRef(),
                denial.equals("scope") ? "other" : base.scopeDigest(), denial.equals("permission") ? Set.of() : base.scopes(),
                denial.equals("data") ? Set.of(DataClass.PUBLIC) : base.visibleClasses());
        assertThatThrownBy(() -> catalog.authorize(denial.equals("wire") ? "unknown" : "wire_lookup",
                denial.equals("revision") ? "v2" : "catalog-v1", current, denial.equals("phase") ? Set.of() : Set.of("lookup"), !denial.equals("call")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void wireIdentityResolvesOnlyTheExplicitlySelectedFrozenBinding() {
        var catalog = catalog(identity(), List.of(descriptor("lookup", "local.v1", "wire_lookup", "catalog-v1", DataClass.PUBLIC)));
        assertThat(catalog.authorize("wire_lookup", "catalog-v1", identity(), Set.of("lookup"), true).bindingId()).isEqualTo("local.v1");
        assertThatThrownBy(() -> catalog.authorize("lookup", "catalog-v1", identity(), Set.of("lookup"), true)).hasMessage("UNKNOWN_WIRE_NAME");
        assertThatThrownBy(() -> catalog(identity(), List.of(descriptor("lookup", "local.v1", "one", "catalog-v1", DataClass.PUBLIC),
                descriptor("lookup", "remote.v2", "two", "catalog-v1", DataClass.PUBLIC)))).hasMessage("AMBIGUOUS_TOOL_BINDING");
        assertThatThrownBy(() -> catalog(identity(), List.of(descriptor("lookup", "local.v1", "same", "catalog-v1", DataClass.PUBLIC),
                descriptor("second", "remote.v2", "same", "catalog-v1", DataClass.PUBLIC)))).hasMessage("DUPLICATE_CATALOG_ID");
    }

    @Test
    void laterPermissionsCannotWidenTheInitialRunAndMutableGrantsAreCopied() {
        var grants = new java.util.HashSet<String>();
        var initial = new Identity("run", "app", "service", "owner", "scope-v1", grants, Set.of(DataClass.PUBLIC));
        var catalog = catalog(initial, List.of(descriptor("lookup", "local.v1", "wire", "catalog-v1", DataClass.PUBLIC)));
        grants.add("read");
        assertThatThrownBy(() -> catalog.authorize("wire", "catalog-v1", identity(), Set.of("lookup"), true)).hasMessage("SCOPE_DENIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERNAL", "SECRET"})
    void internalAndSecretResultsCannotBeAuthorizedIntoTheModel(String value) {
        var all = new Identity("run", "app", "service", "owner", "scope-v1", Set.of("read"), Set.of(DataClass.values()));
        var catalog = catalog(all, List.of(descriptor("lookup", "local.v1", "wire", "catalog-v1", DataClass.valueOf(value))));
        assertThatThrownBy(() -> catalog.authorize("wire", "catalog-v1", all, Set.of("lookup"), true)).hasMessage("MODEL_DATA_CLASS_DENIED");
    }

    @Test
    void writeCapabilitiesUnsupportedSchemasAndMutableNonJsonValuesAreRejected() {
        assertThatThrownBy(() -> new Descriptor("tool", "binding", "wire", "v1", false, Set.of(), DataClass.PUBLIC, "p1", SCHEMA, SCHEMA, Map.of()))
                .hasMessage("WRITE_TOOL_NOT_SUPPORTED");
        assertThatThrownBy(() -> new Descriptor("tool", "binding", "wire", "v1", true, Set.of(), DataClass.PUBLIC, "p1", SCHEMA, SCHEMA,
                Map.of("mutable", new java.util.concurrent.atomic.AtomicInteger(1)))).hasMessage("CATALOG_NON_JSON_VALUE");
        var invalid = new Descriptor("tool", "binding", "wire", "catalog-v1", true, Set.of(), DataClass.PUBLIC, "p1",
                Map.of("unknownKeyword", true), SCHEMA, Map.of());
        assertThatThrownBy(() -> catalog(identity(), List.of(invalid))).hasMessage("UNSUPPORTED_SCHEMA_KEYWORD:unknownKeyword");
    }

    @Test
    void controlledWriteRequiresTheExplicitFactoryAndKeepsTheLegacyConstructorReadOnly() {
        var write = Descriptor.controlledWrite("replace", "replace.local", "replace_text", "catalog-v1",
                Set.of("document.write"), DataClass.DELEGATED, "projection-v2", SCHEMA, SCHEMA, Map.of());

        assertThat(write.readOnly()).isFalse();
        assertThat(write.executionMode()).isEqualTo(ExecutionMode.CONTROLLED_WRITE);
        assertThat(new Descriptor("read", "read.local", "read_document", "catalog-v1", true,
                Set.of("read"), DataClass.DELEGATED, "projection-v1", SCHEMA, SCHEMA, Map.of()).executionMode())
                .isEqualTo(ExecutionMode.READ_ONLY);
        assertThatThrownBy(() -> new Descriptor("replace", "replace.local", "replace_text", "catalog-v1", true,
                Set.of("document.write"), DataClass.DELEGATED, "projection-v2", SCHEMA, SCHEMA, Map.of(),
                ExecutionMode.CONTROLLED_WRITE)).hasMessage("INVALID_EXECUTION_MODE");
    }
}
