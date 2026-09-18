package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.schema.SchemaRegistry;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 单次运行的深冻结目录；外部身份由应用验证，执行时复验权限交集。 */
public final class ToolCatalogSnapshot {
    public enum DataClass { PUBLIC, DELEGATED, INTERNAL, SECRET }

    public record Identity(String runId, String applicationId, String servicePrincipal, String userRef,
                           String scopeDigest, Set<String> scopes, Set<DataClass> visibleClasses) {
        public Identity {
            List.of(runId, applicationId, servicePrincipal, userRef, scopeDigest).forEach(ToolCatalogSnapshot::requireId);
            scopes = Set.copyOf(scopes); visibleClasses = Set.copyOf(visibleClasses);
            requireScopes(scopes);
        }
    }

    public record Descriptor(String toolId, String bindingId, String wireName, String catalogRevision,
                             boolean readOnly, Set<String> requiredScopes, DataClass dataClass,
                             String projectionVersion, Map<String, Object> inputSchema,
                             Map<String, Object> outputSchema, Map<String, Object> bindingMetadata,
                             ExecutionMode executionMode) {
        /** 保留 v1 源码与 JVM 11 参数构造契约；该入口仍然拒绝写工具。 */
        public Descriptor(String toolId, String bindingId, String wireName, String catalogRevision,
                          boolean readOnly, Set<String> requiredScopes, DataClass dataClass,
                          String projectionVersion, Map<String, Object> inputSchema,
                          Map<String, Object> outputSchema, Map<String, Object> bindingMetadata) {
            this(toolId, bindingId, wireName, catalogRevision, legacyMode(readOnly), requiredScopes, dataClass,
                    projectionVersion, inputSchema, outputSchema, bindingMetadata, ExecutionMode.READ_ONLY);
        }

        public Descriptor {
            List.of(toolId, bindingId, wireName, catalogRevision, projectionVersion).forEach(ToolCatalogSnapshot::requireId);
            if (executionMode == null) {
                if (!readOnly) throw new IllegalArgumentException("WRITE_TOOL_NOT_SUPPORTED");
                executionMode = ExecutionMode.READ_ONLY;
            }
            if (readOnly != (executionMode == ExecutionMode.READ_ONLY)) {
                throw new IllegalArgumentException("INVALID_EXECUTION_MODE");
            }
            requiredScopes = Set.copyOf(requiredScopes); Objects.requireNonNull(dataClass);
            requireScopes(requiredScopes);
            inputSchema = freezeMap(inputSchema); outputSchema = freezeMap(outputSchema); bindingMetadata = freezeMap(bindingMetadata);
        }

        public static Descriptor controlledWrite(String toolId, String bindingId, String wireName, String catalogRevision,
                                                 Set<String> requiredScopes, DataClass dataClass, String projectionVersion,
                                                 Map<String, Object> inputSchema, Map<String, Object> outputSchema,
                                                 Map<String, Object> bindingMetadata) {
            return new Descriptor(toolId, bindingId, wireName, catalogRevision, false, requiredScopes, dataClass,
                    projectionVersion, inputSchema, outputSchema, bindingMetadata, ExecutionMode.CONTROLLED_WRITE);
        }

        private static boolean legacyMode(boolean readOnly) {
            if (!readOnly) throw new IllegalArgumentException("WRITE_TOOL_NOT_SUPPORTED");
            return true;
        }
    }

    private final Identity identity;
    private final String revision;
    private final Map<String, Descriptor> byTool;
    private final Map<String, Descriptor> byWire;
    private final Map<String, SchemaRegistry.CompiledSchema> inputs;
    private final Map<String, SchemaRegistry.CompiledSchema> outputs;

    public ToolCatalogSnapshot(Identity identity, String revision, List<Descriptor> selectedBindings) {
        this.identity = Objects.requireNonNull(identity); requireId(revision); this.revision = revision;
        if (selectedBindings.isEmpty() || selectedBindings.size() > 128) throw new IllegalArgumentException("CATALOG_SIZE_LIMIT");
        Map<String, Descriptor> tools = new LinkedHashMap<>(); Map<String, Descriptor> wires = new LinkedHashMap<>();
        Set<String> bindings = new java.util.HashSet<>();
        var inputSchemas = new LinkedHashMap<String, SchemaRegistry.CompiledSchema>();
        var outputSchemas = new LinkedHashMap<String, SchemaRegistry.CompiledSchema>();
        for (Descriptor descriptor : selectedBindings) {
            if (!revision.equals(descriptor.catalogRevision())) throw new IllegalArgumentException("CATALOG_REVISION_MISMATCH");
            if (tools.putIfAbsent(descriptor.toolId(), descriptor) != null) throw new IllegalArgumentException("AMBIGUOUS_TOOL_BINDING");
            if (wires.putIfAbsent(descriptor.wireName(), descriptor) != null || !bindings.add(descriptor.bindingId())) throw new IllegalArgumentException("DUPLICATE_CATALOG_ID");
            inputSchemas.put(descriptor.toolId(), SchemaRegistry.compile(descriptor.inputSchema()));
            outputSchemas.put(descriptor.toolId(), SchemaRegistry.compile(descriptor.outputSchema()));
        }
        byTool = Collections.unmodifiableMap(tools); byWire = Collections.unmodifiableMap(wires);
        inputs = Map.copyOf(inputSchemas); outputs = Map.copyOf(outputSchemas);
    }

    public Descriptor descriptor(String toolId) {
        Descriptor value = byTool.get(toolId);
        if (value == null) throw new IllegalArgumentException("UNKNOWN_TOOL");
        return value;
    }
    public String revision() { return revision; }
    public List<Descriptor> descriptors() { return List.copyOf(byTool.values()); }

    public void validateInput(String toolId, Map<String, Object> arguments) {
        descriptor(toolId);
        inputs.get(toolId).requireValid(arguments);
    }

    public void validateOutput(String toolId, Map<String, Object> output) {
        descriptor(toolId);
        outputs.get(toolId).requireValid(output);
    }

    public Descriptor authorize(String wireName, String requestedRevision, Identity current,
                                Set<String> phaseTools, boolean callAllowed) {
        Descriptor tool = byWire.get(wireName);
        if (tool == null) throw new IllegalArgumentException("UNKNOWN_WIRE_NAME");
        if (!revision.equals(requestedRevision)) throw new IllegalArgumentException("CATALOG_REVISION_MISMATCH");
        if (!identity.runId().equals(current.runId()) || !identity.applicationId().equals(current.applicationId())
                || !identity.servicePrincipal().equals(current.servicePrincipal()) || !identity.userRef().equals(current.userRef())
                || !identity.scopeDigest().equals(current.scopeDigest())) throw new IllegalArgumentException("IDENTITY_SCOPE_MISMATCH");
        if (!phaseTools.contains(tool.toolId())) throw new IllegalArgumentException("TOOL_POLICY");
        if (!identity.scopes().containsAll(tool.requiredScopes()) || !current.scopes().containsAll(tool.requiredScopes())) throw new IllegalArgumentException("SCOPE_DENIED");
        if (Set.of(DataClass.INTERNAL, DataClass.SECRET).contains(tool.dataClass())
                || !identity.visibleClasses().contains(tool.dataClass()) || !current.visibleClasses().contains(tool.dataClass())) throw new IllegalArgumentException("MODEL_DATA_CLASS_DENIED");
        if (!callAllowed) throw new IllegalArgumentException("CALL_POLICY_DENIED");
        return tool;
    }

    private static void requireId(String value) {
        if (value == null || value.isBlank() || value.length() > 128) throw new IllegalArgumentException("INVALID_CATALOG_ID");
    }

    private static void requireScopes(Set<String> scopes) {
        if (scopes.size() > 128) throw new IllegalArgumentException("CATALOG_SCOPE_LIMIT");
        scopes.forEach(ToolCatalogSnapshot::requireId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> freezeMap(Map<String, Object> value) {
        return (Map<String, Object>) freeze(Objects.requireNonNull(value), 0, new int[2]);
    }

    private static Object freeze(Object value, int depth, int[] size) {
        if (depth > 32 || ++size[0] > 4096) throw new IllegalArgumentException("CATALOG_JSON_LIMIT");
        if (value == null || value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof BigInteger || value instanceof BigDecimal) return value;
        if (value instanceof Double number && Double.isFinite(number)) return value;
        if (value instanceof Float number && Float.isFinite(number)) return value;
        if (value instanceof String text) {
            size[1] = Math.addExact(size[1], text.length());
            if (text.length() > 16384 || size[1] > 65536) throw new IllegalArgumentException("CATALOG_JSON_LIMIT");
            return text;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> frozen = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                if (!(key instanceof String)) throw new IllegalArgumentException("CATALOG_JSON_KEY");
                frozen.put((String) freeze(key, depth + 1, size), freeze(item, depth + 1, size));
            });
            return Collections.unmodifiableMap(frozen);
        }
        if (value instanceof List<?> list) {
            List<Object> frozen = new ArrayList<>(); list.forEach(item -> frozen.add(freeze(item, depth + 1, size)));
            return Collections.unmodifiableList(frozen);
        }
        throw new IllegalArgumentException("CATALOG_NON_JSON_VALUE");
    }
}
