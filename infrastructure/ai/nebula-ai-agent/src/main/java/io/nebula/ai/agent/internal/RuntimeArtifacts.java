package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.ToolBinding;
import io.nebula.ai.agent.tool.ToolResultLimits;
import io.nebula.ai.agent.tool.ToolEffectReference;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/** 用既有制品外壳持久化执行收据；不把它当成业务最小成果或模型输入。 */
public final class RuntimeArtifacts {
    private static final String TYPE = "AGENT_EXECUTION_RECORD";
    private static final ToolResultLimits UNRESOLVED = new ToolResultLimits(65536, 16384);
    private static final SchemaRegistry.CompiledSchema REJECTION = SchemaRegistry.compile(Map.of(
            "type", "object", "additionalProperties", false, "required", List.of("reasons", "repairsUsed"),
            "properties", Map.of("reasons", Map.of("type", "array", "minItems", 1, "maxItems", 128,
                    "items", Map.of("type", "string", "minLength", 1, "maxLength", 128)),
                    "repairsUsed", Map.of("type", "integer", "minimum", 0, "maximum", 128))));

    private RuntimeArtifacts() { }

    public static boolean reserved(Artifact artifact) { return artifact.type().startsWith("AGENT_"); }

    public static ToolResultLimits limits(String toolId, List<ToolBinding> tools) {
        return tools.stream().filter(tool -> tool.descriptor().toolId().equals(toolId)).findFirst()
                .map(ToolBinding::limits).orElseGet(() -> {
                    if (!toolId.equals("unresolved")) throw new IllegalArgumentException("UNKNOWN_RECEIPT_TOOL");
                    return UNRESOLVED;
                });
    }

    public static Artifact tool(AgentToolResult result, List<ToolBinding> tools, AgentExecutionContext context) {
        return record("TOOL_RESULT", ProtocolCodec.toolObject(result, limits(result.toolId(), tools)), context);
    }

    public static Artifact effect(ToolEffectReference reference, AgentExecutionContext context) {
        return record("2.0", "TOOL_EFFECT_REFERENCE",
                ProtocolJson.readObject(ProtocolCodec.writeEffect(reference)), context);
    }

    public static Artifact decision(String kind, Object value, AgentExecutionContext context) {
        if (!Set.of("FINALIZATION", "TERMINAL").contains(kind)) throw new IllegalArgumentException("INVALID_RECORD_KIND");
        return record(kind, ProtocolCodec.toObject(value), context);
    }

    public static Artifact rejection(List<String> reasons, int repairs, AgentExecutionContext context) {
        var value = Map.<String, Object>of("reasons", List.copyOf(reasons), "repairsUsed", repairs);
        REJECTION.requireValid(value);
        return record("REJECTION", value, context);
    }

    private static Artifact record(String kind, Map<String, Object> value, AgentExecutionContext context) {
        return record("1.0", kind, value, context);
    }

    private static Artifact record(String version, String kind, Map<String, Object> value, AgentExecutionContext context) {
        return new Artifact(UUID.randomUUID().toString(), TYPE, version, Map.of("kind", kind, "value", value),
                List.of(), "COMPLETE", context.now().toString());
    }

    @SuppressWarnings("unchecked")
    public static void validate(Artifact artifact, String runId, List<ToolBinding> tools, Consumer<Artifact> businessValidator) {
        validate(artifact, runId, toolId -> limits(toolId, tools), businessValidator);
    }

    @SuppressWarnings("unchecked")
    public static void validate(Artifact artifact, String runId, Function<String, ToolResultLimits> limits,
                                Consumer<Artifact> businessValidator) {
        if (!TYPE.equals(artifact.type()) || !Set.of("1.0", "2.0").contains(artifact.schemaVersion()) || !artifact.evidenceRefs().isEmpty()
                || !"COMPLETE".equals(artifact.completeness()) || !artifact.payload().keySet().equals(Set.of("kind", "value"))
                || !(artifact.payload().get("value") instanceof Map<?, ?>)) throw new IllegalArgumentException("INVALID_RUNTIME_RECORD");
        var value = (Map<String, Object>) artifact.payload().get("value");
        String raw = ProtocolJson.write(value);
        if (artifact.schemaVersion().equals("2.0")) {
            if (!"TOOL_EFFECT_REFERENCE".equals(artifact.payload().get("kind"))) throw new IllegalArgumentException("INVALID_RUNTIME_RECORD");
            var effect = ProtocolCodec.readEffect(raw);
            if (!runId.equals(effect.runId())) throw new IllegalArgumentException("RECEIPT_RUN_MISMATCH");
            return;
        }
        switch (String.valueOf(artifact.payload().get("kind"))) {
            case "TOOL_RESULT" -> {
                var result = ProtocolCodec.readTool(raw, limits.apply(String.valueOf(value.get("toolId"))));
                if (!runId.equals(result.runId())) throw new IllegalArgumentException("RECEIPT_RUN_MISMATCH");
                result.artifacts().forEach(businessValidator);
            }
            case "FINALIZATION" -> ProtocolCodec.readFinalization(raw).artifacts().forEach(businessValidator);
            case "TERMINAL" -> ProtocolCodec.readTerminal(raw).artifacts().forEach(businessValidator);
            case "REJECTION" -> REJECTION.requireValid(value);
            default -> throw new IllegalArgumentException("INVALID_RUNTIME_RECORD");
        }
    }
}
