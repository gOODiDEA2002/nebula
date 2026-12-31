package io.nebula.ai.agent.schema;

import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.event.AgentEvent;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.FinalizationResult;
import io.nebula.ai.agent.model.TaskAssessment;
import io.nebula.ai.agent.model.TaskUpdate;
import io.nebula.ai.agent.model.TerminalDecision;
import io.nebula.ai.agent.model.ValidatedProposal;
import io.nebula.ai.agent.model.RecoveryView;
import io.nebula.ai.agent.model.RecoveryDecision;
import io.nebula.ai.agent.model.RecoveryResult;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.ToolResultLimits;
import io.nebula.ai.agent.tool.ToolEffectReference;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.invalid;

/** 公共协议的唯一编解码入口；先校验版本化外壳，再调用值类型的不变量校验。 */
public final class ProtocolCodec {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40)
                    .maxStringLength(ProtocolJson.MAX_PAYLOAD_BYTES).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Map<String, Map<String, Object>> SCHEMAS = loadSchemas();
    private static final Map<String, Map<String, Object>> VERSIONED_SCHEMAS = loadVersionedSchemas();
    private static final Map<String, SchemaRegistry.CompiledSchema> REGISTERED = compile();

    private ProtocolCodec() { }

    public static Map<String, Map<String, Object>> schemas() { return SCHEMAS; }

    /** 存储消费者校验已保存的框架收据；只需原版本限制与业务校验器，不需要活跃工具或源客户端。 */
    public static void validateExecutionRecord(io.nebula.ai.agent.artifact.Artifact artifact, String runId,
                                              java.util.function.Function<String, ToolResultLimits> limits,
                                              java.util.function.Consumer<io.nebula.ai.agent.artifact.Artifact> businessValidator) {
        io.nebula.ai.agent.internal.RuntimeArtifacts.validate(artifact, runId,
                java.util.Objects.requireNonNull(limits), java.util.Objects.requireNonNull(businessValidator));
    }

    /** 对完整公共外壳计算精确、键序无关的提交摘要。 */
    @SuppressWarnings("unchecked")
    public static String fingerprint(Object value) {
        var fields = JSON.readValue(write(value), Map.class);
        return value instanceof AgentRunSnapshot
                ? ProtocolJson.fingerprintSnapshot(fields)
                : ProtocolJson.fingerprint(fields, ProtocolJson.MAX_ENVELOPE_BYTES);
    }

    /** 已校验的协议值转为标准 JSON 对象，用于受限执行记录；不暴露序列化 SDK。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> toObject(Object value) {
        return ProtocolJson.immutableObject(JSON.readValue(write(value), Map.class));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> toolObject(AgentToolResult value, ToolResultLimits limits) {
        return ProtocolJson.immutableObject(JSON.readValue(writeTool(value, limits), Map.class));
    }

    public static String write(Object value) {
        if (value instanceof AgentToolResult) throw invalid("TOOL_LIMITS_REQUIRED");
        return writeValue(value);
    }

    public static String writeTool(AgentToolResult value, ToolResultLimits limits) {
        requirePayloadBudget(value, limits.resultBytes());
        String raw = writeValue(value);
        requireBytes(raw, limits.resultBytes());
        return raw;
    }

    private static String writeValue(Object value) {
        String name = name(value);
        requirePayloadBudget(value, ProtocolJson.MAX_ENVELOPE_BYTES);
        ObjectNode tree = value instanceof ValidatedProposal proposal
                ? JSON.valueToTree(Map.of("schemaId", proposal.schemaId(), "schemaVersion", proposal.schemaVersion(), "payload", proposal.payload()))
                : value instanceof AgentEvent event ? JSON.valueToTree(event.wire())
                : JSON.valueToTree(value);
        if (value instanceof RecoveryView recovery) tree.set("snapshot", JSON.readTree(write(recovery.snapshot())));
        if (value instanceof RecoveryResult recovery) {
            if (recovery.committed() == null) tree.remove("committed");
            else tree.set("committed", JSON.readTree(write(recovery.committed())));
        }
        if (value instanceof AgentRunRequest) {
            omitNull(tree, "previousSnapshotRef");
        } else if (value instanceof AgentRunSnapshot) {
            omitNull(tree, "reasonCode");
            omitNull((ObjectNode) tree.get("request"), "previousSnapshotRef");
            omitNull((ObjectNode) tree.at("/budget/counters"), "stopReason");
            if (((AgentRunSnapshot) value).schemaVersion().equals("1.0")) {
                tree.get("catalog").forEach(tool -> ((ObjectNode) tool).remove("executionMode"));
            }
        }
        if (value instanceof TaskAssessment) omitNull(tree, "clarification");
        if (value instanceof ToolEffectReference) {
            omitNull(tree, "observedHash");
            omitNull(tree, "reasonCode");
        }
        if (value instanceof AgentToolResult) {
            omitNull(tree, "error");
            omitCoverageCursors(tree.get("coverage"));
            tree.get("sourceTrace").forEach(trace -> {
                omitNull((ObjectNode) trace, "sourceVersion");
                omitNull((ObjectNode) trace, "partition");
                omitNull((ObjectNode) trace, "errorCode");
                omitNull((ObjectNode) trace, "reusedFromInvocationId");
            });
        }
        if (tree.has("requirementResults")) {
            tree.get("requirementResults").forEach(result -> omitNull((ObjectNode) result, "subjectRef"));
        }
        String raw = tree.toString();
        validate(raw, name);
        return raw;
    }

    public static AgentRunRequest readRequest(String raw) {
        validate(raw, "runRequest");
        return JSON.readValue(raw, AgentRunRequest.class);
    }

    public static AgentEvent readEvent(String raw) {
        validate(raw, "event");
        return JSON.readValue(raw, AgentEvent.class);
    }

    public static AgentRunSnapshot readSnapshot(String raw) {
        validate(raw, "runSnapshot");
        return JSON.readValue(raw, AgentRunSnapshot.class);
    }

    public static RecoveryView readRecoveryView(String raw) {
        validate(raw, "recoveryView");
        return JSON.readValue(raw, RecoveryView.class);
    }

    public static RecoveryDecision readRecoveryDecision(String raw) {
        validate(raw, "recoveryDecision");
        return JSON.readValue(raw, RecoveryDecision.class);
    }

    public static RecoveryResult readRecoveryResult(String raw) {
        validate(raw, "recoveryResult");
        return JSON.readValue(raw, RecoveryResult.class);
    }

    public static AgentToolResult readTool(String raw, ToolResultLimits limits) {
        requireBytes(raw, limits.resultBytes());
        validate(raw, "toolResult");
        return JSON.readValue(raw, AgentToolResult.class);
    }

    public static String writeEffect(ToolEffectReference value) { return writeValue(value); }

    public static ToolEffectReference readEffect(String raw) {
        validate(raw, "toolEffectReference");
        return JSON.readValue(raw, ToolEffectReference.class);
    }

    public static TaskAssessment readAssessment(String raw) {
        validate(raw, "taskAssessment");
        return JSON.readValue(raw, TaskAssessment.class);
    }

    public static TaskUpdate readUpdate(String raw) {
        validate(raw, "taskUpdate");
        return JSON.readValue(raw, TaskUpdate.class);
    }

    public static FinalizationResult readFinalization(String raw) {
        validate(raw, "finalizationResult");
        return JSON.readValue(raw, FinalizationResult.class);
    }

    public static TerminalDecision readTerminal(String raw) {
        validate(raw, "terminalDecision");
        return JSON.readValue(raw, TerminalDecision.class);
    }

    public static Map<String, Object> readProposalPayload(String raw, String schemaId, String schemaVersion) {
        validate(raw, "validatedProposal");
        var tree = JSON.readTree(raw);
        if (!schemaId.equals(tree.get("schemaId").asString()) || !schemaVersion.equals(tree.get("schemaVersion").asString())) {
            throw invalid("PROPOSAL_VERSION");
        }
        return ProtocolJson.readObject(tree.get("payload").toString());
    }

    /** 模型只看到获准数据、同一覆盖摘要及安全错误码，不收到内部制品和追踪。 */
    public static String modelReply(AgentToolResult result, ToolResultLimits limits) {
        writeTool(result, limits);
        ObjectNode tree = JSON.valueToTree(Map.of("status", result.status(), "coverage", result.coverage(), "data", result.modelView()));
        omitCoverageCursors(tree.get("coverage"));
        if (result.error() != null) tree.set("error", JSON.valueToTree(result.error()));
        String raw = tree.toString();
        requireBytes(raw, limits.modelBytes());
        return raw;
    }

    /** 从已经通过执行器验证的收据生成旧轮引用；工具 ID 不表示可重新读取全文的唯一结果地址。 */
    public static String modelReference(AgentToolResult result) {
        ObjectNode tree = JSON.valueToTree(Map.of("toolId", result.toolId(), "status", result.status(),
                "coverage", result.coverage(), "omitted", true));
        omitCoverageCursors(tree.get("coverage"));
        if (result.error() != null) tree.set("error", JSON.valueToTree(result.error()));
        String raw = tree.toString();
        requireBytes(raw, ProtocolJson.MAX_ENVELOPE_BYTES);
        return raw;
    }

    private static void omitCoverageCursors(JsonNode coverage) {
        coverage.get("subjects").forEach(subject -> omitNull((ObjectNode) subject, "nextCursor"));
    }

    private static void requireBytes(String raw, int limit) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > limit) throw invalid("BYTE_LIMIT");
    }

    private static void requirePayloadBudget(Object value, int limit) {
        if (value instanceof RecoveryView recovery) { requirePayloadBudget(recovery.snapshot(), limit); return; }
        if (value instanceof RecoveryResult recovery && recovery.committed() != null) { requirePayloadBudget(recovery.committed(), limit); return; }
        var payloads = new java.util.ArrayList<Map<String, Object>>();
        if (value instanceof AgentRunSnapshot snapshot) {
            payloads.add(snapshot.request().input());
            payloads.add(snapshot.state());
            snapshot.artifacts().forEach(artifact -> payloads.add(artifact.payload()));
        } else if (value instanceof AgentToolResult tool) {
            payloads.add(tool.modelView());
            tool.artifacts().forEach(artifact -> payloads.add(artifact.payload()));
        } else if (value instanceof TaskUpdate update) {
            payloads.add(update.state());
            update.artifacts().forEach(artifact -> payloads.add(artifact.payload()));
        } else if (value instanceof FinalizationResult result) {
            result.artifacts().forEach(artifact -> payloads.add(artifact.payload()));
        } else if (value instanceof TerminalDecision decision) {
            decision.artifacts().forEach(artifact -> payloads.add(artifact.payload()));
        }
        long used = 0;
        for (var payload : payloads) {
            used += ProtocolJson.write(payload).getBytes(StandardCharsets.UTF_8).length;
            if (used > limit) throw invalid("BYTE_LIMIT");
        }
    }

    private static String name(Object value) {
        if (value instanceof RecoveryView) return "recoveryView";
        if (value instanceof RecoveryDecision) return "recoveryDecision";
        if (value instanceof RecoveryResult) return "recoveryResult";
        if (value instanceof AgentRunRequest) return "runRequest";
        if (value instanceof AgentEvent) return "event";
        if (value instanceof AgentRunSnapshot) return "runSnapshot";
        if (value instanceof TaskAssessment) return "taskAssessment";
        if (value instanceof AgentToolResult) return "toolResult";
        if (value instanceof TaskUpdate) return "taskUpdate";
        if (value instanceof FinalizationResult) return "finalizationResult";
        if (value instanceof TerminalDecision) return "terminalDecision";
        if (value instanceof ValidatedProposal) return "validatedProposal";
        if (value instanceof ToolEffectReference) return "toolEffectReference";
        throw invalid("TYPE");
    }

    private static void validate(String raw, String name) {
        String key = schemaKey(raw, name);
        REGISTERED.get(key).requireValid(raw);
        // 复用唯一公共快照 Schema，不在恢复外壳中复制一份可漂移的快照定义。
        if (name.equals("recoveryView")) {
            String snapshot = JSON.readTree(raw).get("snapshot").toString();
            REGISTERED.get(schemaKey(snapshot, "runSnapshot")).requireValid(snapshot);
        }
        if (name.equals("recoveryResult")) {
            var committed = JSON.readTree(raw).get("committed");
            if (committed != null) REGISTERED.get(schemaKey(committed.toString(), "runSnapshot")).requireValid(committed.toString());
        }
    }

    private static String schemaKey(String raw, String name) {
        if (!Set.of("runSnapshot", "recoveryView", "recoveryResult", "toolEffectReference").contains(name)) {
            return name;
        }
        JsonNode version = JSON.readTree(raw).get("schemaVersion");
        if (version == null || !version.isString()) throw invalid("VERSION");
        if ("1.0".equals(version.asString())) return name;
        String key = name + "@" + version.asString();
        if (!REGISTERED.containsKey(key)) throw invalid("VERSION");
        return key;
    }

    private static void omitNull(ObjectNode node, String name) {
        if (node.path(name).isNull()) node.remove(name);
    }

    private static Map<String, Map<String, Object>> loadSchemas() {
        var schemas = new LinkedHashMap<String, Map<String, Object>>();
        for (String name : new String[]{"runRequest", "runSnapshot", "taskAssessment", "toolResult", "taskUpdate",
                "terminalDecision", "finalizationResult", "validatedProposal", "event", "recoveryView", "recoveryDecision", "recoveryResult"}) {
            String path = "/agent/schema/" + name + "-1.0.json";
            try (var input = ProtocolCodec.class.getResourceAsStream(path)) {
                if (input == null) throw new IllegalStateException("PROTOCOL_SCHEMA_MISSING:" + name);
                byte[] bytes = input.readNBytes(SchemaRegistry.MAX_SCHEMA_BYTES + 1);
                if (bytes.length > SchemaRegistry.MAX_SCHEMA_BYTES) throw new IllegalStateException("PROTOCOL_SCHEMA_LIMIT:" + name);
                schemas.put(name, ProtocolJson.readObject(new String(bytes, StandardCharsets.UTF_8)));
            } catch (IOException error) {
                throw new IllegalStateException("PROTOCOL_SCHEMA_UNREADABLE:" + name, error);
            }
        }
        return Map.copyOf(schemas);
    }

    private static Map<String, Map<String, Object>> loadVersionedSchemas() {
        var schemas = new LinkedHashMap<String, Map<String, Object>>();
        for (String name : new String[]{"runSnapshot", "toolEffectReference", "recoveryView", "recoveryResult"}) {
            String path = "/agent/schema/" + name + "-2.0.json";
            try (var input = ProtocolCodec.class.getResourceAsStream(path)) {
                if (input == null) throw new IllegalStateException("PROTOCOL_SCHEMA_MISSING:" + name + "@2.0");
                byte[] bytes = input.readNBytes(SchemaRegistry.MAX_SCHEMA_BYTES + 1);
                if (bytes.length > SchemaRegistry.MAX_SCHEMA_BYTES) throw new IllegalStateException("PROTOCOL_SCHEMA_LIMIT:" + name + "@2.0");
                schemas.put(name + "@2.0", ProtocolJson.readObject(new String(bytes, StandardCharsets.UTF_8)));
            } catch (IOException error) {
                throw new IllegalStateException("PROTOCOL_SCHEMA_UNREADABLE:" + name + "@2.0", error);
            }
        }
        return Map.copyOf(schemas);
    }

    private static Map<String, SchemaRegistry.CompiledSchema> compile() {
        var result = new LinkedHashMap<String, SchemaRegistry.CompiledSchema>();
        SCHEMAS.forEach((name, schema) -> result.put(name, SchemaRegistry.compile(schema)));
        VERSIONED_SCHEMAS.forEach((name, schema) -> result.put(name, SchemaRegistry.compile(schema)));
        return Map.copyOf(result);
    }
}
